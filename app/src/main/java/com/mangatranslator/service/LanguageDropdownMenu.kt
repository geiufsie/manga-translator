package com.mangatranslator.service

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.util.UiStrings

/**
 * Pure-Kotlin placement math for [LanguageDropdownMenu] (JVM unit-testable).
 * Aligns the popup's right edge with the trigger button's right edge, syncs width cleanly
 * with the trigger, clamps inside horizontal screen margins, and auto-flips upward when
 * space below (including soft keyboard insets) is tighter than space above.
 */
internal object LanguageDropdownPlacement {

    data class Placement(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val openUpward: Boolean
    )

    fun compute(
        anchorLeft: Int,
        anchorTop: Int,
        anchorRight: Int,
        anchorBottom: Int,
        rootWidth: Int,
        rootHeight: Int,
        safeTop: Int,
        safeBottom: Int,
        minWidthPx: Int,
        maxWidthPx: Int,
        preferredHeightPx: Int,
        minHeightPx: Int,
        gapPx: Int,
        screenMarginPx: Int
    ): Placement {
        val safeRootW = rootWidth.coerceAtLeast(1)
        val safeRootH = rootHeight.coerceAtLeast(1)
        val maxAllowedW = (safeRootW - screenMarginPx * 2).coerceAtLeast(1)
        val anchorW = (anchorRight - anchorLeft).coerceAtLeast(0)
        val width = anchorW
            .coerceAtLeast(minWidthPx)
            .coerceAtMost(maxWidthPx)
            .coerceAtMost(maxAllowedW)

        // Align right edge of menu with right edge of trigger, clamped inside safe horizontal margins
        val maxLeft = (safeRootW - screenMarginPx - width).coerceAtLeast(screenMarginPx)
        val left = (anchorRight - width).coerceIn(screenMarginPx, maxLeft)

        val effectiveTop = safeTop.coerceIn(0, safeRootH)
        val effectiveBottom = safeBottom.coerceIn(effectiveTop, safeRootH)
        val spaceBelow = (effectiveBottom - (anchorBottom + gapPx) - screenMarginPx).coerceAtLeast(0)
        val spaceAbove = ((anchorTop - gapPx) - effectiveTop - screenMarginPx).coerceAtLeast(0)

        val openUpward = spaceBelow < preferredHeightPx && spaceAbove > spaceBelow
        val availSpace = if (openUpward) spaceAbove else spaceBelow
        val height = if (availSpace >= minHeightPx) {
            preferredHeightPx.coerceAtMost(availSpace)
        } else {
            availSpace.coerceAtLeast(minHeightPx.coerceAtMost(effectiveBottom - effectiveTop))
        }

        val rawTop = if (openUpward) {
            anchorTop - gapPx - height
        } else {
            anchorBottom + gapPx
        }
        val maxTop = (effectiveBottom - screenMarginPx - height).coerceAtLeast(effectiveTop)
        val top = rawTop.coerceIn(effectiveTop, maxTop)

        return Placement(
            left = left,
            top = top,
            width = width,
            height = height,
            openUpward = openUpward
        )
    }
}

/**
 * Native-feeling floating Language Dropdown Menu mounted into QuickPanel's top-level [hostRoot].
 *
 * Key properties:
 *  - Anchored precisely to [anchorView] with right-edge alignment & automatic flip up/down.
 *  - Lives in [hostRoot] above the bottom sheet so scrolling is 100% independent of QuickPanel
 *    and opening/closing causes zero layout shift on underlying content.
 *  - Fixed top search field separated by a hairline divider from a uniformly-sized scrollable list
 *    with Material ripple feedback and clear selected state.
 */
internal class LanguageDropdownMenu(
    private val context: Context,
    private val kit: QuickPanelUiKit,
    private val hostRoot: FrameLayout,
    private val anchorView: View,
    private val chevronView: View?,
    private val dpToPx: (Int) -> Int,
    private val getSelected: () -> TargetLanguage,
    private val onSelect: (TargetLanguage) -> Unit
) {
    private var overlayLayer: FrameLayout? = null
    private var menuCard: LinearLayout? = null
    private var searchInput: EditText? = null
    private var isClosing = false
    private var hostLayoutListener: View.OnLayoutChangeListener? = null

    private val floatingSurface = 0xFF1A1A20.toInt()
    private val searchSurface = 0xFF101014.toInt()
    private val borderElevated = 0xFF34343D.toInt()
    private val menuScrimColor = 0x33000000.toInt()
    private val rippleColor = 0x26FFFFFF.toInt()
    private val rowHeightPx get() = dpToPx(40)

    init {
        anchorView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                dismissImmediate()
            }
        })
    }

    val isShowing: Boolean get() = overlayLayer != null && !isClosing

    fun toggle() {
        if (isShowing) dismiss() else show()
    }

    fun show() {
        if (overlayLayer != null) {
            dismissImmediate()
        }
        if (!anchorView.isAttachedToWindow || !hostRoot.isAttachedToWindow) return
        isClosing = false

        val k = kit
        val currentSelected = getSelected()

        // Full-screen subtle scrim inside hostRoot so tapping outside dismisses only this menu
        val layer = FrameLayout(context).apply {
            setBackgroundColor(menuScrimColor)
            alpha = 0f
            isClickable = true
            isFocusableInTouchMode = true
            elevation = dpToPx(16).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismiss() }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    true
                } else false
            }
        }

        // Floating menu card synced with QuickPanel Monochrome Dark tokens
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = k.borderedBg(floatingSurface, borderElevated, radiusDp = 12, borderWidthDp = 1)
            elevation = dpToPx(12).toFloat()
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }

        // Fixed Search Header
        val searchHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(8), dpToPx(8), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val searchBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = k.borderedBg(searchSurface, k.BORDER, radiusDp = 8, borderWidthDp = 1)
            setPadding(dpToPx(10), dpToPx(0), dpToPx(6), dpToPx(0))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(34)
            )
        }
        val input = EditText(context).apply {
            hint = UiStrings.s("Tìm ngôn ngữ...", "Search language...")
            setHintTextColor(k.MUTED_FG)
            setTextColor(k.CARD_FG)
            textSize = 12f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            background = null
            setPadding(0, 0, dpToPx(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val clearBtn = TextView(context).apply {
            text = "×"
            textSize = 15f
            setTextColor(k.MUTED_FG)
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = buildRippleDrawable(Color.TRANSPARENT, radiusDp = 6)
            layoutParams = LinearLayout.LayoutParams(dpToPx(24), dpToPx(24))
            setOnClickListener { input.setText("") }
        }
        searchBox.addView(input)
        searchBox.addView(clearBtn)
        searchHeader.addView(searchBox)
        card.addView(searchHeader)

        // Crisp 1px divider separating fixed search bar from scrollable list
        card.addView(View(context).apply {
            setBackgroundColor(k.DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            )
        })

        // Independently Scrollable Language List
        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(4), dpToPx(4), dpToPx(4), dpToPx(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(inner)
        }
        card.addView(scroll)

        fun populate(query: String) {
            inner.removeAllViews()
            val matches = TargetLanguage.entries.filter { it.matchesQuery(query) }
            if (matches.isEmpty()) {
                inner.addView(TextView(context).apply {
                    text = UiStrings.s("Không tìm thấy ngôn ngữ", "No matching language")
                    textSize = 12f
                    setTextColor(k.MUTED_FG)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dpToPx(48)
                    )
                })
                return
            }

            var selectedRowIndex = -1
            matches.forEachIndexed { idx, lang ->
                val isSelected = lang == currentSelected
                if (isSelected) selectedRowIndex = idx

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    background = buildRippleDrawable(
                        baseColor = if (isSelected) k.PRIMARY_15 else Color.TRANSPARENT,
                        radiusDp = 8
                    )
                    setPadding(dpToPx(10), 0, dpToPx(10), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        rowHeightPx
                    )
                    setOnClickListener {
                        onSelect(lang)
                        dismiss()
                    }
                }
                row.addView(TextView(context).apply {
                    text = lang.displayName
                    textSize = 12.5f
                    setTextColor(if (isSelected) k.CARD_FG else 0xFFD4D4D8.toInt())
                    setTypeface(Typeface.DEFAULT, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(context).apply {
                    text = if (isSelected) "✓" else lang.shortCode
                    textSize = if (isSelected) 12f else 10.5f
                    setTextColor(if (isSelected) k.PRIMARY else k.MUTED_FG)
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    gravity = Gravity.END
                    setPadding(dpToPx(8), 0, 0, 0)
                })
                inner.addView(row)
            }

            // When opening with empty query, scroll so active selection is visible near top
            if (query.isEmpty() && selectedRowIndex > 2) {
                val targetY = ((selectedRowIndex - 1) * rowHeightPx).coerceAtLeast(0)
                scroll.post { scroll.scrollTo(0, targetY) }
            } else {
                scroll.scrollTo(0, 0)
            }
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                clearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                populate(q)
            }
        })

        populate("")

        val placement = computeCurrentPlacement()
        val cardLp = FrameLayout.LayoutParams(placement.width, placement.height).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = placement.left
            topMargin = placement.top
        }
        layer.addView(card, cardLp)
        hostRoot.addView(layer)

        overlayLayer = layer
        menuCard = card
        searchInput = input

        // Re-clamp placement smoothly when IME opens/closes or screen orientation changes
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (overlayLayer != null && !isClosing) {
                updatePlacement()
            }
        }
        hostLayoutListener = layoutListener
        hostRoot.addOnLayoutChangeListener(layoutListener)
        layer.setOnApplyWindowInsetsListener { v, insets ->
            if (overlayLayer != null && !isClosing) {
                v.post { updatePlacement() }
            }
            insets
        }

        // Smooth native open animation (no layout shift)
        val slideOffset = dpToPx(6).toFloat() * if (placement.openUpward) 1f else -1f
        layer.animate().alpha(1f).setDuration(140L).start()
        card.pivotX = placement.width.toFloat()
        card.pivotY = if (placement.openUpward) placement.height.toFloat() else 0f
        card.alpha = 0f
        card.scaleY = 0.94f
        card.translationY = slideOffset
        card.animate()
            .alpha(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        setAnchorOpenState(true)
    }

    fun dismiss() {
        val layer = overlayLayer ?: return
        val card = menuCard ?: run {
            dismissImmediate()
            return
        }
        if (isClosing) return
        isClosing = true
        hideKeyboard()
        setAnchorOpenState(false)

        layer.animate().cancel()
        layer.animate().alpha(0f).setDuration(110L).start()
        card.animate().cancel()
        card.animate()
            .alpha(0f)
            .scaleY(0.96f)
            .setDuration(110L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { dismissImmediate() }
            .start()
    }

    fun dismissImmediate() {
        hideKeyboard()
        hostLayoutListener?.let { hostRoot.removeOnLayoutChangeListener(it) }
        hostLayoutListener = null
        menuCard?.animate()?.cancel()
        overlayLayer?.let { layer ->
            (layer.parent as? FrameLayout)?.removeView(layer)
        }
        overlayLayer = null
        menuCard = null
        searchInput = null
        isClosing = false
        setAnchorOpenState(false)
    }

    private fun updatePlacement() {
        val card = menuCard ?: return
        if (!anchorView.isAttachedToWindow || !hostRoot.isAttachedToWindow) return
        val p = computeCurrentPlacement()
        val lp = (card.layoutParams as? FrameLayout.LayoutParams) ?: return
        if (lp.leftMargin != p.left || lp.topMargin != p.top || lp.width != p.width || lp.height != p.height) {
            lp.leftMargin = p.left
            lp.topMargin = p.top
            lp.width = p.width
            lp.height = p.height
            card.layoutParams = lp
        }
    }

    private fun computeCurrentPlacement(): LanguageDropdownPlacement.Placement {
        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchorView.getLocationInWindow(anchorLoc)
        hostRoot.getLocationInWindow(rootLoc)

        val anchorLeft = anchorLoc[0] - rootLoc[0]
        val anchorTop = anchorLoc[1] - rootLoc[1]
        val anchorRight = anchorLeft + anchorView.width
        val anchorBottom = anchorTop + anchorView.height

        var safeTop = 0
        var safeBottom = hostRoot.height
        val insets = hostRoot.rootWindowInsets
        if (insets != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sys = insets.getInsets(WindowInsets.Type.systemBars())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            safeTop = sys.top
            safeBottom = (hostRoot.height - maxOf(sys.bottom, ime.bottom)).coerceAtLeast(safeTop)
        }

        return LanguageDropdownPlacement.compute(
            anchorLeft = anchorLeft,
            anchorTop = anchorTop,
            anchorRight = anchorRight,
            anchorBottom = anchorBottom,
            rootWidth = hostRoot.width,
            rootHeight = hostRoot.height,
            safeTop = safeTop,
            safeBottom = safeBottom,
            minWidthPx = dpToPx(180),
            maxWidthPx = dpToPx(240),
            preferredHeightPx = dpToPx(296),
            minHeightPx = dpToPx(144),
            gapPx = dpToPx(6),
            screenMarginPx = dpToPx(10)
        )
    }

    private fun setAnchorOpenState(open: Boolean) {
        val k = kit
        anchorView.background = buildRippleDrawable(
            baseColor = if (open) k.SECONDARY else k.SEC_50,
            borderColor = if (open) 0xFF3F3F46.toInt() else k.BORDER,
            radiusDp = 9
        )
        chevronView?.animate()?.rotation(if (open) 180f else 0f)?.setDuration(140L)?.start()
    }

    private fun hideKeyboard() {
        val input = searchInput ?: return
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
        } catch (_: Exception) {}
    }

    private fun buildRippleDrawable(
        baseColor: Int,
        borderColor: Int? = null,
        radiusDp: Int = 8
    ): RippleDrawable {
        val radiusPx = dpToPx(radiusDp).toFloat()
        val content = GradientDrawable().apply {
            setColor(baseColor)
            cornerRadius = radiusPx
            if (borderColor != null) setStroke(dpToPx(1), borderColor)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }
}
