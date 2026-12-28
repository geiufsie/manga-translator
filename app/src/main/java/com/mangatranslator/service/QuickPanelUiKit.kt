package com.mangatranslator.service

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.mangatranslator.util.UiStrings

/**
 * Monochrome Dark design system & shared UI component library for QuickPanel.
 * Uses clean flat card rows separated by 1px hairline dividers (no box-in-box clutter),
 * zero decorative icons, high contrast, and thumb-friendly touch targets.
 */
class QuickPanelUiKit(
    val context: Context,
    val dpToPx: (Int) -> Int
) {
    // Monochrome Dark Design Tokens
    val SCRIM       = 0x99000000.toInt()   // 60% dim overlay above sheet
    val BG          = 0xFF0C0C0E.toInt()   // sheet background
    val CARD        = 0xFF16161A.toInt()   // section card surface
    val SEC_50      = 0xFF1C1C21.toInt()   // nested input / sub-item surface
    val SECONDARY   = 0xFF222228.toInt()   // inactive switch track / secondary buttons
    val SEC_60      = 0xFF1E1E24.toInt()   // segmented control track
    val BORDER      = 0xFF26262C.toInt()   // 1dp card hairline border
    val DIVIDER     = 0xFF232329.toInt()   // 1px internal row hairline divider
    val HANDLE      = 0xFF3F3F46.toInt()   // top drag handle pill
    val CARD_FG     = 0xFFF4F4F5.toInt()   // primary text
    val MUTED_FG    = 0xFF8E8E98.toInt()   // secondary / inactive text
    val PRIMARY     = 0xFFF4F4F5.toInt()   // active monochrome surface / active switch track
    val PRIMARY_15  = 0x1AFFFFFF.toInt()   // subtle monochrome active tint
    val PRIMARY_FG  = 0xFF0C0C0E.toInt()   // dark text / thumb on light PRIMARY surface

    // Semantic colors (strictly restrained: monochrome for neutral/ok, muted red ONLY for error/delete)
    val DESTRUCTIVE = 0xFFE05252.toInt()
    val DESTR_15    = 0x22E05252.toInt()
    val GREEN       = 0xFFD4D4D8.toInt()
    val GREEN_BG    = 0x1AFFFFFF.toInt()
    val WARN        = 0xFFA1A1AA.toInt()
    val WARN_BG     = 0xFF222228.toInt()

    // Compatibility Aliases
    val SURF       get() = CARD
    val SURF2      get() = SECONDARY
    val TXT        get() = CARD_FG
    val TXT2       get() = MUTED_FG
    val ACCENT     get() = PRIMARY
    val ACCENT_BG  get() = PRIMARY_15
    val DIV        get() = DIVIDER

    val P get() = dpToPx(14)

    //  PRIMITIVES

    fun roundBg(color: Int, radiusDp: Int = 8): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dpToPx(radiusDp).toFloat()
        }

    fun topRoundBg(color: Int, radiusDp: Int = 18): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            val r = dpToPx(radiusDp).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

    fun borderedBg(
        fill: Int,
        border: Int,
        radiusDp: Int = 12,
        borderWidthDp: Int = 1
    ): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dpToPx(radiusDp).toFloat()
            setStroke(dpToPx(borderWidthDp), border)
        }

    fun rippleBg(
        content: Drawable? = null,
        radiusDp: Int = 8,
        rippleColor: Int = 0x22FFFFFF
    ): RippleDrawable {
        val mask = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = dpToPx(radiusDp).toFloat()
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    //  MONOCHROME TOGGLE SWITCH (Canvas-drawn, smooth thumb slide)

    inner class ToggleSwitch(
        context: Context,
        private var isOn: Boolean,
        private val onChanged: (Boolean) -> Unit
    ) : View(context) {

        private val trackW = dpToPx(42).toFloat()
        private val trackH = dpToPx(24).toFloat()
        private val thumbR = dpToPx(9).toFloat()
        private val inset  = dpToPx(3).toFloat()
        private var animFraction = if (isOn) 1f else 0f
        private var thumbAnim: ValueAnimator? = null

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpToPx(1).toFloat()
            color = 0xFF34343D.toInt()
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        init {
            setOnClickListener {
                isOn = !isOn
                animateThumbTo(if (isOn) 1f else 0f)
                onChanged(isOn)
            }
        }

        private fun animateThumbTo(target: Float) {
            thumbAnim?.cancel()
            if (!isAttachedToWindow) {
                animFraction = target
                invalidate()
                return
            }
            thumbAnim = ValueAnimator.ofFloat(animFraction, target).apply {
                duration = 130L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    animFraction = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun setChecked(checked: Boolean) {
            if (isOn == checked && animFraction == if (checked) 1f else 0f) return
            isOn = checked
            animateThumbTo(if (checked) 1f else 0f)
        }

        fun isChecked(): Boolean = isOn

        override fun onDetachedFromWindow() {
            thumbAnim?.cancel()
            thumbAnim = null
            super.onDetachedFromWindow()
        }

        override fun onMeasure(wSpec: Int, hSpec: Int) {
            setMeasuredDimension(trackW.toInt(), trackH.toInt())
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = trackH / 2f
            trackPaint.color = if (isOn) PRIMARY else SECONDARY
            canvas.drawRoundRect(0f, 0f, trackW, trackH, r, r, trackPaint)
            if (!isOn) {
                val halfStroke = strokePaint.strokeWidth / 2f
                canvas.drawRoundRect(
                    halfStroke, halfStroke,
                    trackW - halfStroke, trackH - halfStroke,
                    r, r, strokePaint
                )
            }
            thumbPaint.color = if (isOn) PRIMARY_FG else MUTED_FG
            val startX = inset + thumbR
            val endX = trackW - inset - thumbR
            val cx = startX + (endX - startX) * animFraction
            val cy = trackH / 2f
            canvas.drawCircle(cx, cy, thumbR, thumbPaint)
        }
    }

    fun toggleSwitch(checked: Boolean, onChanged: (Boolean) -> Unit): ToggleSwitch =
        ToggleSwitch(context, checked, onChanged)

    //  SECTION CARD (Flat list container)

    fun section(
        title: String,
        description: String? = null,
        action: View? = null,
        content: (LinearLayout) -> Unit
    ): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = borderedBg(CARD, BORDER, 12)
            setPadding(dpToPx(14), dpToPx(10), dpToPx(14), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(10) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(6) }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            textSize = 11.5f
            letterSpacing = 0.03f
            setTextColor(MUTED_FG)
            setTypeface(null, Typeface.BOLD)
        })
        if (!description.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = description
                textSize = 10.5f
                setTextColor(MUTED_FG)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(1) }
            })
        }
        header.addView(textCol)
        if (action != null) header.addView(action)
        card.addView(header)

        content(card)
        return card
    }

    /**
     * Collapsible accordion card for secondary/advanced settings.
     * Pure text state toggle on the right (no chevron icons).
     */
    fun collapsibleSection(
        title: String,
        summaryProvider: () -> String,
        initiallyExpanded: Boolean = false,
        content: (LinearLayout, refreshSummary: () -> Unit) -> Unit
    ): View {
        var expanded = initiallyExpanded
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = borderedBg(CARD, BORDER, 12)
            setPadding(dpToPx(14), dpToPx(10), dpToPx(14), dpToPx(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(10) }
        }

        val chevronTv = TextView(context).apply {
            text = "▾"
            textSize = 12f
            setTextColor(MUTED_FG)
            gravity = Gravity.CENTER
            rotation = if (expanded) 180f else 0f
            setPadding(dpToPx(8), 0, 0, 0)
        }
        fun refreshSummary() {
            chevronTv.rotation = if (expanded) 180f else 0f
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (expanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpToPx(6) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(30)
            background = rippleBg(null, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(context).apply {
                text = title
                textSize = 11.5f
                letterSpacing = 0.03f
                setTextColor(MUTED_FG)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(chevronTv)
            setOnClickListener {
                expanded = !expanded
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                refreshSummary()
            }
        }

        card.addView(header)
        content(body, ::refreshSummary)
        card.addView(body)
        refreshSummary()
        return card
    }

    fun hairlineDivider(): View = View(context).apply {
        setBackgroundColor(DIVIDER)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        )
    }

    //  FLAT TOGGLE ROW (Flush inside section card)

    fun toggleRow(
        label: String,
        desc: String? = null,
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(42)
            background = rippleBg(null, 8)
            setPadding(0, dpToPx(7), 0, dpToPx(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(10)
            }
        }
        textCol.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(CARD_FG)
        })
        if (!desc.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = desc
                textSize = 11f
                setTextColor(MUTED_FG)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(1) }
            })
        }
        row.addView(textCol)

        val sw = toggleSwitch(checked, onCheckedChange)
        row.addView(sw)
        row.setOnClickListener { sw.performClick() }
        return row
    }

    //  INLINE SEGMENT ROW (Label left + compact segmented control right)

    fun <T> inlineSegmentRow(
        label: String,
        options: List<Pair<T, String>>,
        selected: T,
        segmentWeight: Float = 1.15f,
        onSelect: (T) -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(44)
            setPadding(0, dpToPx(6), 0, dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(CARD_FG)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(10)
            }
        })
        val seg = segmentedControl(options, selected, compact = true, onSelect = onSelect)
        seg.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, segmentWeight)
        row.addView(seg)
        return row
    }

    //  RADIO ROW

    fun radioRow(
        label: String,
        sublabel: String? = null,
        badge: String? = null,
        selected: Boolean,
        onSelect: () -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (selected) borderedBg(PRIMARY_15, PRIMARY, 10)
                         else borderedBg(SEC_50, BORDER, 10)
            minimumHeight = dpToPx(42)
            setPadding(dpToPx(12), dpToPx(9), dpToPx(12), dpToPx(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(6) }
            setOnClickListener { onSelect() }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(if (selected) CARD_FG else MUTED_FG)
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        })
        if (!sublabel.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = sublabel
                textSize = 11f
                setTextColor(MUTED_FG)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(1) }
            })
        }
        row.addView(textCol)

        if (!badge.isNullOrBlank()) {
            row.addView(TextView(context).apply {
                text = badge
                textSize = 10f
                setTextColor(if (selected) CARD_FG else MUTED_FG)
                background = roundBg(SECONDARY, 6)
                setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
            })
        }
        return row
    }

    //  SEGMENTED CONTROL

    fun <T> segmentedControl(
        options: List<Pair<T, String>>,
        selected: T,
        compact: Boolean = false,
        onSelect: (T) -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = borderedBg(SEC_60, BORDER, 9)
            val p = dpToPx(if (compact) 2 else 3)
            setPadding(p, p, p, p)
        }
        val btns = mutableListOf<TextView>()
        var cur = selected

        fun refresh() {
            btns.forEachIndexed { i, btn ->
                val active = options[i].first == cur
                btn.background = if (active) roundBg(PRIMARY, 7) else null
                btn.setTextColor(if (active) PRIMARY_FG else MUTED_FG)
                btn.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        options.forEach { (value, label) ->
            val btn = TextView(context).apply {
                this.text = label
                textSize = if (compact) 11.5f else 12f
                gravity = Gravity.CENTER
                maxLines = 1
                val vPad = dpToPx(if (compact) 6 else 8)
                setPadding(dpToPx(4), vPad, dpToPx(4), vPad)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (cur != value) {
                        cur = value
                        refresh()
                        onSelect(value)
                    }
                }
            }
            btns.add(btn)
            row.addView(btn)
        }
        refresh()
        return row
    }

    //  CHIP

    fun chip(
        label: String,
        active: Boolean,
        onClick: () -> Unit
    ): View = TextView(context).apply {
        text = label
        textSize = 11.5f
        gravity = Gravity.CENTER
        background = if (active) borderedBg(PRIMARY, PRIMARY, 8)
                     else borderedBg(SEC_50, BORDER, 8)
        setTextColor(if (active) PRIMARY_FG else MUTED_FG)
        setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        setPadding(dpToPx(11), dpToPx(6), dpToPx(11), dpToPx(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dpToPx(6) }
        setOnClickListener { onClick() }
    }

    //  FLAT STEPPER ROW

    class StepperHandle(
        val root: LinearLayout,
        val prevButton: TextView,
        val valueView: TextView,
        val nextButton: TextView
    )

    fun stepperWithHandle(
        label: String,
        value: String,
        onPrev: () -> Unit = {},
        onNext: () -> Unit = {}
    ): StepperHandle {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(42)
            setPadding(0, dpToPx(6), 0, dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(CARD_FG)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val btnSize = dpToPx(30)
        val prevBtn = TextView(context).apply {
            text = "-"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(CARD_FG)
            background = rippleBg(borderedBg(SECONDARY, BORDER, 7), 7)
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
            setOnClickListener { onPrev() }
        }
        row.addView(prevBtn)

        val valueTv = TextView(context).apply {
            text = value
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(PRIMARY)
            setTypeface(null, Typeface.BOLD)
            minWidth = dpToPx(50)
        }
        row.addView(valueTv)

        val nextBtn = TextView(context).apply {
            text = "+"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(CARD_FG)
            background = rippleBg(borderedBg(SECONDARY, BORDER, 7), 7)
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
            setOnClickListener { onNext() }
        }
        row.addView(nextBtn)

        return StepperHandle(row, prevBtn, valueTv, nextBtn)
    }

    fun stepper(
        label: String,
        value: String,
        onPrev: () -> Unit,
        onNext: () -> Unit
    ): View = stepperWithHandle(label, value, onPrev, onNext).root

    //  COMPACT SLIDER ROW (Monochrome SeekBar, flush inside card)

    fun sliderRow(
        label: String,
        desc: String? = null,
        value: Int,
        min: Int,
        max: Int,
        step: Int = 1,
        format: ((Int) -> String)? = null,
        marks: List<String>? = null,
        onChange: (Int) -> Unit
    ): View {
        val fmt = format ?: { it.toString() }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(8), 0, dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(4) }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(CARD_FG)
        })
        if (!desc.isNullOrBlank()) {
            textCol.addView(TextView(context).apply {
                text = desc
                textSize = 11f
                setTextColor(MUTED_FG)
            })
        }
        topRow.addView(textCol)

        val valueBadge = TextView(context).apply {
            text = fmt(value)
            textSize = 11.5f
            setTextColor(CARD_FG)
            setTypeface(null, Typeface.BOLD)
            background = roundBg(SECONDARY, 6)
            setPadding(dpToPx(8), dpToPx(3), dpToPx(8), dpToPx(3))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(5)
                marginEnd = dpToPx(5)
            }
        }

        val controlRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun makeBtn(symbol: String) = TextView(context).apply {
            this.text = symbol
            textSize = 14f
            setTextColor(CARD_FG)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            val sz = dpToPx(28)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            background = borderedBg(SECONDARY, BORDER, 7)
        }
        val minusBtn = makeBtn("-")
        val plusBtn = makeBtn("+")
        controlRow.addView(minusBtn)
        controlRow.addView(valueBadge)
        controlRow.addView(plusBtn)
        topRow.addView(controlRow)
        container.addView(topRow)

        val steps = if (step > 0) (max - min) / step else (max - min)
        val seekBar = SeekBar(context).apply {
            this.max = steps
            progress = if (step > 0) (value - min) / step else (value - min)
            progressTintList = ColorStateList.valueOf(PRIMARY)
            thumbTintList = ColorStateList.valueOf(PRIMARY)
            progressBackgroundTintList = ColorStateList.valueOf(0xFF2E2E36.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val actual = min + p * step
                        valueBadge.text = fmt(actual)
                        onChange(actual)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        container.addView(seekBar)

        fun adjustBy(delta: Int) {
            val newProgress = (seekBar.progress + delta).coerceIn(0, steps)
            seekBar.progress = newProgress
            val actual = min + newProgress * step
            valueBadge.text = fmt(actual)
            onChange(actual)
        }
        minusBtn.setOnClickListener { adjustBy(-1) }
        plusBtn.setOnClickListener { adjustBy(1) }

        if (!marks.isNullOrEmpty()) {
            val marksRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(2) }
            }
            marks.forEach { m ->
                marksRow.addView(TextView(context).apply {
                    text = m
                    textSize = 9.5f
                    setTextColor(MUTED_FG)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
            }
            container.addView(marksRow)
        }

        return container
    }

    //  HORIZONTAL SCROLL CHIPS

    fun hScrollChips(content: (LinearLayout) -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content(row)
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(8) }
        }
    }

    //  ACTION BUTTON

    fun actionButton(
        label: String,
        color: Int = CARD_FG,
        bgColor: Int = SECONDARY,
        borderColor: Int = BORDER,
        onClick: () -> Unit
    ): View = TextView(context).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(color)
        setTypeface(null, Typeface.BOLD)
        background = rippleBg(borderedBg(bgColor, borderColor, 9), 9)
        minimumHeight = dpToPx(38)
        setPadding(dpToPx(14), dpToPx(8), dpToPx(14), dpToPx(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpToPx(6); bottomMargin = dpToPx(2) }
        setOnClickListener { onClick() }
    }

    //  FLAT NAV ROW (Pure text, zero chevron icons)

    fun navButton(
        label: String,
        valueText: String? = null,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(42)
            background = rippleBg(null, 8)
            setPadding(0, dpToPx(8), 0, dpToPx(8))
            isEnabled = enabled
            isClickable = enabled
            alpha = if (enabled) 1f else 0.4f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { if (isEnabled) onClick() }
        }

        row.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(CARD_FG)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        if (!valueText.isNullOrBlank()) {
            row.addView(TextView(context).apply {
                text = valueText
                textSize = 12f
                setTextColor(MUTED_FG)
                background = borderedBg(SECONDARY, BORDER, 7)
                setPadding(dpToPx(10), dpToPx(4), dpToPx(10), dpToPx(4))
            })
        }
        return row
    }

    //  DROPDOWN SELECT (Pure text, zero triangles/checkmarks)

    class DropdownHandle(
        val root: LinearLayout,
        val triggerLabel: TextView,
        val triggerSub: TextView
    )

    fun <T> dropdownSelect(
        options: List<Pair<T, String>>,
        selectedKey: T,
        sublabels: List<String>? = null,
        badges: List<View?>? = null,
        triggerAction: View? = null,
        onSelect: (T) -> Unit
    ): View = dropdownSelectWithHandle(
        options = options,
        selectedKey = selectedKey,
        sublabels = sublabels,
        badges = badges,
        triggerAction = triggerAction,
        onSelect = onSelect
    ).root

    fun <T> dropdownSelectWithHandle(
        options: List<Pair<T, String>>,
        selectedKey: T,
        sublabels: List<String>? = null,
        badges: List<View?>? = null,
        triggerAction: View? = null,
        onSelect: (T) -> Unit
    ): DropdownHandle {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        var currentKey = selectedKey
        val selectedIdx = options.indexOfFirst { it.first == currentKey }.coerceAtLeast(0)

        val triggerLabel = TextView(context).apply {
            text = options[selectedIdx].second
            textSize = 13f
            setTextColor(CARD_FG)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setSingleLine()
        }
        val triggerSub = TextView(context).apply {
            text = sublabels?.getOrNull(selectedIdx) ?: ""
            textSize = 10.5f
            setTextColor(MUTED_FG)
            setSingleLine()
            visibility = if (sublabels?.getOrNull(selectedIdx).isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        val actionHint = TextView(context).apply {
            text = "▾"
            textSize = 12f
            setTextColor(MUTED_FG)
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), 0, 0, 0)
        }
        val triggerInfo = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(triggerLabel)
            addView(triggerSub)
        }
        val triggerBadgeContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fun updateTriggerBadge(idx: Int) {
            triggerBadgeContainer.removeAllViews()
            badges?.getOrNull(idx)?.let { b ->
                (b.parent as? android.view.ViewGroup)?.removeView(b)
                triggerBadgeContainer.addView(b)
            }
        }
        updateTriggerBadge(selectedIdx)

        val triggerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rippleBg(borderedBg(SEC_50, BORDER, 9), 9)
            minimumHeight = dpToPx(42)
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            addView(triggerInfo)
            addView(triggerBadgeContainer)
            if (triggerAction != null) {
                (triggerAction.parent as? android.view.ViewGroup)?.removeView(triggerAction)
                addView(triggerAction)
            }
            addView(actionHint)
        }

        val popup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = borderedBg(BG, BORDER, 9)
            setPadding(dpToPx(4), dpToPx(4), dpToPx(4), dpToPx(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpToPx(6) }
        }

        val maxListHeightPx = dpToPx(240)
        val listInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val listScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val boundedH = MeasureSpec.makeMeasureSpec(maxListHeightPx, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, boundedH)
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (canScrollVertically(-1) || canScrollVertically(1)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (canScrollVertically(-1) || canScrollVertically(1)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            tag = QuickPanelController.TAG_NO_TAB_SWIPE
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(listInner)
        }

        fun buildPopup() {
            popup.removeAllViews()
            listInner.removeAllViews()
            options.forEachIndexed { i, (key, label) ->
                val isSelected = key == currentKey
                val itemRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dpToPx(38)
                    setPadding(dpToPx(10), dpToPx(7), dpToPx(10), dpToPx(7))
                    background = rippleBg(if (isSelected) roundBg(PRIMARY_15, 7) else null, 7)
                    setOnClickListener {
                        currentKey = key
                        triggerLabel.text = label
                        triggerLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                        triggerSub.text = sublabels?.getOrNull(i) ?: ""
                        triggerSub.visibility = if (sublabels?.getOrNull(i).isNullOrEmpty()) View.GONE else View.VISIBLE
                        updateTriggerBadge(i)
                        actionHint.animate().rotation(0f).setDuration(140L).start()
                        popup.visibility = View.GONE
                        buildPopup()
                        onSelect(key)
                    }
                }
                val itemInfo = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                itemInfo.addView(TextView(context).apply {
                    text = label
                    textSize = 13f
                    setTextColor(if (isSelected) CARD_FG else MUTED_FG)
                    setTypeface(Typeface.DEFAULT, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    setSingleLine()
                })
                sublabels?.getOrNull(i)?.let { sub ->
                    if (sub.isNotEmpty()) {
                        itemInfo.addView(TextView(context).apply {
                            text = sub
                            textSize = 10f
                            setTextColor(MUTED_FG)
                            setSingleLine()
                        })
                    }
                }
                itemRow.addView(itemInfo)
                badges?.getOrNull(i)?.let { badge ->
                    if (badge is TextView) {
                        itemRow.addView(TextView(context).apply {
                            text = badge.text
                            textSize = 11f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(badge.currentTextColor)
                            gravity = Gravity.END
                            setPadding(dpToPx(8), 0, 0, 0)
                        })
                    }
                }
                listInner.addView(itemRow)
            }
            popup.addView(listScroll)
        }
        buildPopup()

        triggerRow.setOnClickListener {
            if (popup.visibility == View.VISIBLE) {
                popup.visibility = View.GONE
                actionHint.animate().rotation(0f).setDuration(140L).start()
            } else {
                buildPopup()
                popup.visibility = View.VISIBLE
                actionHint.animate().rotation(180f).setDuration(140L).start()
            }
        }

        container.addView(triggerRow)
        container.addView(popup)
        return DropdownHandle(container, triggerLabel, triggerSub)
    }
}
