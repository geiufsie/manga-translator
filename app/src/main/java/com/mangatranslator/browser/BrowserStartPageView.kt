package com.mangatranslator.browser

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.mangatranslator.service.QuickPanelUiKit

/**
 * Monochrome dark Start Page displayed when launching [BrowserActivity] or tapping Home.
 * Keeps the screen focused on the primary task: searching/opening sites, saved sites grid,
 * recent history, and a subtle 1-tap switch into Overlay mode.
 */
class BrowserStartPageView(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val kit: QuickPanelUiKit,
    private val onOpenUrl: (String) -> Unit,
    private val onLaunchOverlay: () -> Unit,
    private val onBookmarksChanged: () -> Unit
) : ScrollView(activity) {

    private val dp = kit.dpToPx
    private val searchInput: EditText
    private val bookmarksContainer: LinearLayout
    private val historySection: LinearLayout
    private val historyListContainer: LinearLayout

    init {
        setBackgroundColor(kit.BG)
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }

        // --- BRAND HEADER (Minimal) ---
        body.addView(TextView(activity).apply {
            text = "Manga Translator"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            letterSpacing = -0.01f
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(20)
        })

        // --- SEARCH / URL PILL BAR ---
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 24, 1)
            setPadding(dp(10), dp(4), dp(5), dp(4))
        }

        searchBox.addView(
            BrowserUi.iconView(
                context = activity,
                kit = kit,
                icon = BrowserUi.Icon.SEARCH,
                desc = "Tìm kiếm",
                tint = kit.MUTED_FG,
                sizeDp = 30,
                iconPaddingDp = 6
            )
        )

        searchInput = EditText(activity).apply {
            hint = "Tìm kiếm hoặc nhập địa chỉ"
            setHintTextColor(kit.MUTED_FG)
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitSearch()
                    true
                } else false
            }
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginStart = dp(2)
            marginEnd = dp(4)
        })

        searchBox.addView(
            BrowserUi.iconView(
                context = activity,
                kit = kit,
                icon = BrowserUi.Icon.ARROW_RIGHT,
                desc = "Đi",
                tint = kit.PRIMARY_FG,
                sizeDp = 36,
                iconPaddingDp = 8
            ) { submitSearch() }.apply {
                background = kit.rippleBg(kit.roundBg(kit.PRIMARY, 18), 18, 0x33000000)
            }
        )

        body.addView(searchBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(26)
        })

        // --- SAVED SITES / BOOKMARKS GRID ---
        body.addView(TextView(activity).apply {
            text = "TRANG ĐÃ LƯU"
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.03f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
            marginStart = dp(2)
        })

        bookmarksContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(bookmarksContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(22)
        })

        // --- RECENT HISTORY SECTION ---
        historySection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val histHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        histHeader.addView(TextView(activity).apply {
            text = "GẦN ĐÂY"
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.03f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(2)
        })
        histHeader.addView(TextView(activity).apply {
            text = "Xóa"
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = kit.rippleBg(null, 6)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener {
                BrowserUi.showConfirmDialog(
                    activity = activity,
                    kit = kit,
                    title = "Xóa lịch sử?",
                    message = "Toàn bộ trang đã truy cập gần đây sẽ bị xóa.",
                    confirmLabel = "Xóa",
                    destructive = true
                ) {
                    BrowserStorage.clearHistory(prefs)
                    refresh()
                }
            }
        })
        historySection.addView(histHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        historyListContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 12, 1)
        }
        historySection.addView(historyListContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(historySection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(20)
        })

        // --- COMPACT OVERLAY SWITCH ---
        val overlayRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            background = kit.rippleBg(kit.borderedBg(kit.CARD, kit.BORDER, 12, 1), 12)
            setPadding(dp(12), dp(10), dp(14), dp(10))
            setOnClickListener { onLaunchOverlay() }
        }
        overlayRow.addView(
            BrowserUi.iconView(
                context = activity,
                kit = kit,
                icon = BrowserUi.Icon.LAYERS,
                desc = "Overlay",
                tint = kit.CARD_FG,
                sizeDp = 30,
                iconPaddingDp = 5
            ),
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) }
        )
        overlayRow.addView(TextView(activity).apply {
            text = "Dịch trên ứng dụng khác"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        overlayRow.addView(TextView(activity).apply {
            text = "Overlay"
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            background = kit.borderedBg(kit.SECONDARY, kit.BORDER, 7, 1)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        })

        body.addView(overlayRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        addView(body, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refresh()
    }

    fun clearSearchText() {
        searchInput.setText("")
    }

    fun refresh() {
        renderBookmarksGrid()
        renderHistoryList()
    }

    private fun submitSearch() {
        val raw = searchInput.text.toString().trim()
        if (raw.isEmpty()) return
        hideKeyboard()
        onOpenUrl(raw)
    }

    private fun hideKeyboard() {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun renderBookmarksGrid() {
        bookmarksContainer.removeAllViews()
        val bookmarks = BrowserStorage.loadBookmarks(prefs)

        val cols = 4
        val totalSlots = bookmarks.size + 1 // +1 for Add tile
        var idx = 0
        while (idx < totalSlots) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until cols) {
                val cell = if (idx < bookmarks.size) {
                    buildBookmarkTile(bookmarks[idx])
                } else if (idx == bookmarks.size) {
                    buildAddTile()
                } else {
                    View(activity)
                }
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                idx++
            }
            bookmarksContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
    }

    private fun buildBookmarkTile(entry: BrowserEntry): View {
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = entry.title
            background = kit.rippleBg(null, 12)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setOnClickListener { onOpenUrl(entry.url) }
            setOnLongClickListener {
                showBookmarkActionsDialog(entry)
                true
            }
        }
        tile.addView(TextView(activity).apply {
            text = BrowserStorage.siteInitial(entry.title, entry.url)
            gravity = Gravity.CENTER
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.borderedBg(kit.CARD, kit.BORDER, 15, 1)
        }, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            bottomMargin = dp(6)
        })
        tile.addView(TextView(activity).apply {
            text = entry.title
            gravity = Gravity.CENTER
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return tile
    }

    private fun buildAddTile(): View {
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = "Thêm trang"
            background = kit.rippleBg(null, 12)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setOnClickListener {
                showBookmarkEditorDialog(activity, prefs, existing = null) {
                    refresh()
                    onBookmarksChanged()
                }
            }
        }
        tile.addView(TextView(activity).apply {
            text = "+"
            gravity = Gravity.CENTER
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            background = kit.borderedBg(kit.SEC_50, kit.BORDER, 15, 1)
        }, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            bottomMargin = dp(6)
        })
        tile.addView(TextView(activity).apply {
            text = "Thêm"
            gravity = Gravity.CENTER
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return tile
    }

    private fun showBookmarkActionsDialog(entry: BrowserEntry) {
        BrowserUi.showActionSheet(
            activity = activity,
            kit = kit,
            title = entry.title,
            items = listOf(
                BrowserUi.SheetItem("Mở trang", subtitle = BrowserStorage.displayHost(entry.url)) {
                    onOpenUrl(entry.url)
                },
                BrowserUi.SheetItem("Chỉnh sửa") {
                    showBookmarkEditorDialog(activity, prefs, existing = entry) {
                        refresh()
                        onBookmarksChanged()
                    }
                },
                BrowserUi.SheetItem("Xóa", destructive = true) {
                    BrowserStorage.removeBookmark(prefs, entry.url)
                    refresh()
                    onBookmarksChanged()
                    Toast.makeText(activity, "Đã xóa ${entry.title}", Toast.LENGTH_SHORT).show()
                }
            )
        )
    }

    private fun renderHistoryList() {
        historyListContainer.removeAllViews()
        val history = BrowserStorage.loadHistory(prefs).take(MAX_VISIBLE_HISTORY)
        if (history.isEmpty()) {
            historySection.visibility = View.GONE
            return
        }
        historySection.visibility = View.VISIBLE

        history.forEachIndexed { index, entry ->
            if (index > 0) {
                historyListContainer.addView(View(activity).apply {
                    setBackgroundColor(kit.DIVIDER)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = dp(52)
                    marginEnd = dp(14)
                })
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = kit.rippleBg(null, 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { onOpenUrl(entry.url) }
                setOnLongClickListener {
                    showHistoryActionsDialog(entry)
                    true
                }
            }
            row.addView(TextView(activity).apply {
                text = BrowserStorage.siteInitial(entry.title, entry.url)
                gravity = Gravity.CENTER
                setTextColor(kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                background = kit.roundBg(kit.SECONDARY, 8)
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                marginEnd = dp(10)
            })

            val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(activity).apply {
                text = entry.title
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(activity).apply {
                text = BrowserStorage.displayHost(entry.url)
                setTextColor(kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            historyListContainer.addView(row)
        }
    }

    private fun showHistoryActionsDialog(entry: BrowserEntry) {
        BrowserUi.showActionSheet(
            activity = activity,
            kit = kit,
            title = entry.title,
            items = listOf(
                BrowserUi.SheetItem("Mở trang", subtitle = BrowserStorage.displayHost(entry.url)) {
                    onOpenUrl(entry.url)
                },
                BrowserUi.SheetItem("Lưu trang") {
                    val saved = BrowserStorage.addOrUpdateBookmark(prefs, entry.title, entry.url)
                    if (saved) {
                        refresh()
                        onBookmarksChanged()
                        Toast.makeText(activity, "Đã lưu trang", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "Địa chỉ không hợp lệ", Toast.LENGTH_SHORT).show()
                    }
                },
                BrowserUi.SheetItem("Xóa khỏi lịch sử", destructive = true) {
                    BrowserStorage.removeHistoryEntry(prefs, entry.url)
                    refresh()
                }
            )
        )
    }

    companion object {
        private const val MAX_VISIBLE_HISTORY = 6

        /** Reusable Add / Edit bookmark dialog shared by Start Page and [BrowserActivity]. */
        fun showBookmarkEditorDialog(
            activity: Activity,
            prefs: SharedPreferences,
            existing: BrowserEntry? = null,
            prefillTitle: String = "",
            prefillUrl: String = "",
            onSaved: () -> Unit
        ) {
            val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
            val kit = QuickPanelUiKit(activity, dp)
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val titleEt = BrowserUi.styledInput(
                context = activity,
                kit = kit,
                hint = "Tên trang",
                initialText = existing?.title ?: prefillTitle
            ).apply {
                imeOptions = EditorInfo.IME_ACTION_NEXT
            }
            val urlEt = BrowserUi.styledInput(
                context = activity,
                kit = kit,
                hint = "https://example.com",
                initialText = existing?.url ?: prefillUrl,
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            ).apply {
                imeOptions = EditorInfo.IME_ACTION_DONE
            }
            container.addView(titleEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            container.addView(urlEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            fun saveBookmark(): Boolean {
                val ok = BrowserStorage.addOrUpdateBookmark(
                    prefs = prefs,
                    title = titleEt.text.toString(),
                    rawUrl = urlEt.text.toString(),
                    originalUrl = existing?.url
                )
                return if (!ok) {
                    Toast.makeText(activity, "Địa chỉ không hợp lệ", Toast.LENGTH_SHORT).show()
                    false
                } else {
                    onSaved()
                    Toast.makeText(
                        activity,
                        if (existing == null) "Đã thêm trang" else "Đã cập nhật",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
            }

            val dlg = BrowserUi.showCardDialog(
                activity = activity,
                kit = kit,
                title = if (existing == null) "Thêm trang" else "Sửa trang",
                body = container,
                primaryLabel = "Lưu",
                neutralLabel = if (existing != null) "Xóa" else null,
                neutralDestructive = true,
                onNeutral = if (existing != null) {
                    {
                        BrowserStorage.removeBookmark(prefs, existing.url)
                        onSaved()
                        Toast.makeText(activity, "Đã xóa ${existing.title}", Toast.LENGTH_SHORT).show()
                    }
                } else null,
                onPrimary = ::saveBookmark
            )
            urlEt.setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    if (saveBookmark()) dlg?.dismiss()
                    true
                } else false
            }
        }
    }
}
