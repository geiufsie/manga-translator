package com.mangatranslator.browser

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mangatranslator.service.QuickPanelUiKit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shared monochrome dark UI primitives, minimal vector icons, and dialogs matching
 * [QuickPanelUiKit] across `MainActivity`, `BrowserActivity`, `BrowserStartPageView`,
 * `BrowserSettingsSheet`, and `ReaderActivity`.
 */
internal object BrowserUi {

    enum class Icon {
        BACK,
        ARROW_RIGHT,
        HOME,
        SETTINGS,
        MORE,
        CLOSE,
        SEARCH,
        LAYERS,
        PLUS,
        INCOGNITO
    }

    data class SheetItem(
        val label: String,
        val subtitle: String? = null,
        val value: String? = null,
        val selected: Boolean = false,
        val destructive: Boolean = false,
        val onClick: () -> Unit
    )

    private val trackedDialogs = java.util.WeakHashMap<Activity, MutableSet<Dialog>>()

    fun trackDialog(activity: Activity, dialog: Dialog): Dialog {
        synchronized(trackedDialogs) {
            trackedDialogs.getOrPut(activity) { mutableSetOf() }.add(dialog)
        }
        dialog.setOnDismissListener {
            synchronized(trackedDialogs) {
                trackedDialogs[activity]?.remove(dialog)
            }
        }
        return dialog
    }

    fun dismissTrackedDialogs(activity: Activity) {
        val list = synchronized(trackedDialogs) {
            trackedDialogs.remove(activity)?.toList().orEmpty()
        }
        for (dlg in list) {
            runCatching { if (dlg.isShowing) dlg.dismiss() }
        }
    }

    fun applyDarkSystemBars(activity: Activity, statusBarColor: Int, navBarColor: Int = statusBarColor) {
        val window = activity.window ?: return
        window.setBackgroundDrawable(ColorDrawable(statusBarColor))
        if (android.os.Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            run {
                window.statusBarColor = statusBarColor
                window.navigationBarColor = navBarColor
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    fun maxSheetHeight(activity: Activity, fraction: Float): Int {
        val screenH = activity.resources.displayMetrics.heightPixels
        return (screenH * fraction).toInt().coerceAtLeast(1)
    }

    fun iconView(
        context: Context,
        kit: QuickPanelUiKit,
        icon: Icon,
        desc: String,
        tint: Int = kit.CARD_FG,
        sizeDp: Int = 36,
        iconPaddingDp: Int = 8,
        onClick: (() -> Unit)? = null
    ): ImageView {
        val dp = kit.dpToPx
        return ImageView(context).apply {
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageDrawable(VectorIconDrawable(icon, tint))
            val pad = dp(iconPaddingDp)
            setPadding(pad, pad, pad, pad)
            if (onClick != null) {
                background = kit.rippleBg(null, sizeDp / 2)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }
    }

    fun styledInput(
        context: Context,
        kit: QuickPanelUiKit,
        hint: String,
        initialText: String = "",
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true
    ): EditText {
        val dp = kit.dpToPx
        return EditText(context).apply {
            this.hint = hint
            setHintTextColor(kit.MUTED_FG)
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setText(initialText)
            setSelection(text.length)
            this.isSingleLine = singleLine
            this.inputType = inputType
            background = kit.borderedBg(kit.SEC_50, kit.BORDER, 10, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = dp(44)
        }
    }

    fun showActionSheet(
        activity: Activity,
        kit: QuickPanelUiKit,
        title: String,
        items: List<SheetItem>,
        headerActionLabel: String? = null,
        headerActionDestructive: Boolean = false,
        onHeaderAction: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = kit.dpToPx

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(0.6f)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.topRoundBg(kit.BG, 18)
            setPadding(dp(16), dp(10), dp(16), dp(18))
        }

        // Handle
        root.addView(View(activity).apply {
            background = kit.roundBg(kit.HANDLE, 2)
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })

        // Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        header.addView(TextView(activity).apply {
            text = title
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (headerActionLabel != null && onHeaderAction != null) {
            header.addView(TextView(activity).apply {
                text = headerActionLabel
                setTextColor(if (headerActionDestructive) kit.DESTRUCTIVE else kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                background = kit.rippleBg(null, 8)
                setPadding(dp(10), dp(6), dp(6), dp(6))
                setOnClickListener {
                    dialog.dismiss()
                    onHeaderAction()
                }
            })
        }
        root.addView(header)

        // List inside flat bordered card
        val listCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 12, 1)
        }

        items.forEachIndexed { idx, item ->
            if (idx > 0) {
                listCard.addView(View(activity).apply {
                    setBackgroundColor(kit.DIVIDER)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = dp(14)
                    marginEnd = dp(14)
                })
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                background = kit.rippleBg(null, 10)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener {
                    dialog.dismiss()
                    item.onClick()
                }
            }

            val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(activity).apply {
                text = item.label
                setTextColor(
                    when {
                        item.destructive -> kit.DESTRUCTIVE
                        item.selected -> kit.PRIMARY
                        else -> kit.CARD_FG
                    }
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = if (item.selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (!item.subtitle.isNullOrBlank()) {
                textCol.addView(TextView(activity).apply {
                    text = item.subtitle
                    setTextColor(kit.MUTED_FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                })
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (!item.value.isNullOrBlank()) {
                row.addView(TextView(activity).apply {
                    text = item.value
                    setTextColor(kit.MUTED_FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(10), 0, 0, 0)
                })
            } else if (item.selected) {
                row.addView(View(activity).apply {
                    background = kit.roundBg(kit.PRIMARY, 4)
                }, LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                    marginStart = dp(10)
                })
            }

            listCard.addView(row)
        }

        val maxH = maxSheetHeight(activity, 0.58f)
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listCard)
        }
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(dp(16) + bars.left, dp(10), dp(16) + bars.right, dp(18) + bars.bottom)
            insets
        }
        trackDialog(activity, dialog)
        dialog.show()
    }

    fun showConfirmDialog(
        activity: Activity,
        kit: QuickPanelUiKit,
        title: String,
        message: String? = null,
        confirmLabel: String,
        cancelLabel: String = "Hủy",
        destructive: Boolean = false,
        onConfirm: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = kit.dpToPx

        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (!message.isNullOrBlank()) {
            body.addView(TextView(activity).apply {
                text = message
                setTextColor(kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }

        showCardDialog(
            activity = activity,
            kit = kit,
            title = title,
            body = if (!message.isNullOrBlank()) body else null,
            primaryLabel = confirmLabel,
            primaryDestructive = destructive,
            cancelLabel = cancelLabel,
            onPrimary = {
                onConfirm()
                true
            }
        )
    }

    /**
     * Centered monochrome dark card dialog.
     * Return `true` from [onPrimary] to dismiss, or `false` to keep the dialog open on validation error.
     */
    fun showCardDialog(
        activity: Activity,
        kit: QuickPanelUiKit,
        title: String,
        body: View?,
        primaryLabel: String,
        primaryDestructive: Boolean = false,
        cancelLabel: String = "Hủy",
        neutralLabel: String? = null,
        neutralDestructive: Boolean = false,
        onNeutral: (() -> Unit)? = null,
        onPrimary: () -> Boolean
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val dp = kit.dpToPx

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(0.62f)
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 16, 1)
            setPadding(dp(18), dp(18), dp(18), dp(16))
            isClickable = true
            isFocusable = true
        }

        card.addView(TextView(activity).apply {
            text = title
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = if (body != null) dp(12) else dp(16)
        })

        if (body != null) {
            card.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(18)
            })
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (neutralLabel != null && onNeutral != null) {
            btnRow.addView(TextView(activity).apply {
                text = neutralLabel
                gravity = Gravity.CENTER
                setTextColor(if (neutralDestructive) kit.DESTRUCTIVE else kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                background = kit.rippleBg(null, 9)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener {
                    dialog.dismiss()
                    onNeutral()
                }
            })
            btnRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        } else {
            btnRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        }

        btnRow.addView(TextView(activity).apply {
            text = cancelLabel
            gravity = Gravity.CENTER
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = kit.rippleBg(kit.borderedBg(kit.SECONDARY, kit.BORDER, 9, 1), 9)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        btnRow.addView(TextView(activity).apply {
            text = primaryLabel
            gravity = Gravity.CENTER
            setTextColor(if (primaryDestructive) Color.WHITE else kit.PRIMARY_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            val fill = if (primaryDestructive) kit.DESTRUCTIVE else kit.PRIMARY
            background = kit.rippleBg(kit.roundBg(fill, 9), 9, 0x33000000)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener {
                if (onPrimary()) {
                    dialog.dismiss()
                }
            }
        })

        card.addView(btnRow)

        val wrapperInner = LinearLayout(activity).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            gravity = Gravity.CENTER
            setOnClickListener { if (dialog.isShowing) dialog.dismiss() }
            addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val wrapperScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                wrapperInner,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }

        dialog.setContentView(wrapperScroll)
        dialog.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.CENTER)
        }
        ViewCompat.setOnApplyWindowInsetsListener(wrapperScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        trackDialog(activity, dialog)
        dialog.show()
        return dialog
    }

    /** Crisp 24x24 viewport monochrome line icon drawable. */
    private class VectorIconDrawable(
        private val icon: Icon,
        private val color: Int
    ) : Drawable() {

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = this@VectorIconDrawable.color
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = this@VectorIconDrawable.color
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val size = minOf(w, h)
            val s = size / 24f
            val ox = b.left + (w - size) / 2f
            val oy = b.top + (h - size) / 2f

            strokePaint.strokeWidth = 1.9f * s

            canvas.save()
            canvas.translate(ox, oy)
            when (icon) {
                Icon.BACK -> {
                    val p = Path().apply {
                        moveTo(15f * s, 5.5f * s)
                        lineTo(8.5f * s, 12f * s)
                        lineTo(15f * s, 18.5f * s)
                    }
                    canvas.drawPath(p, strokePaint)
                }
                Icon.ARROW_RIGHT -> {
                    canvas.drawLine(5.5f * s, 12f * s, 18f * s, 12f * s, strokePaint)
                    val p = Path().apply {
                        moveTo(12.5f * s, 6.5f * s)
                        lineTo(18f * s, 12f * s)
                        lineTo(12.5f * s, 17.5f * s)
                    }
                    canvas.drawPath(p, strokePaint)
                }
                Icon.HOME -> {
                    val roof = Path().apply {
                        moveTo(4f * s, 10.5f * s)
                        lineTo(12f * s, 4f * s)
                        lineTo(20f * s, 10.5f * s)
                    }
                    canvas.drawPath(roof, strokePaint)
                    val house = Path().apply {
                        moveTo(6f * s, 10f * s)
                        lineTo(6f * s, 19.5f * s)
                        lineTo(18f * s, 19.5f * s)
                        lineTo(18f * s, 10f * s)
                    }
                    canvas.drawPath(house, strokePaint)
                }
                Icon.SETTINGS -> {
                    val cx = 12f * s
                    val cy = 12f * s
                    canvas.drawCircle(cx, cy, 3.1f * s, strokePaint)
                    val gear = Path()
                    val teeth = 8
                    val rOuter = 9.0f * s
                    val rInner = 6.4f * s
                    for (i in 0 until teeth) {
                        val base = i * 360.0 / teeth
                        val a1 = Math.toRadians(base - 11.0)
                        val a2 = Math.toRadians(base - 7.0)
                        val a3 = Math.toRadians(base + 7.0)
                        val a4 = Math.toRadians(base + 11.0)
                        val x1 = cx + (rInner * cos(a1)).toFloat()
                        val y1 = cy + (rInner * sin(a1)).toFloat()
                        val x2 = cx + (rOuter * cos(a2)).toFloat()
                        val y2 = cy + (rOuter * sin(a2)).toFloat()
                        val x3 = cx + (rOuter * cos(a3)).toFloat()
                        val y3 = cy + (rOuter * sin(a3)).toFloat()
                        val x4 = cx + (rInner * cos(a4)).toFloat()
                        val y4 = cy + (rInner * sin(a4)).toFloat()
                        if (i == 0) gear.moveTo(x1, y1) else gear.lineTo(x1, y1)
                        gear.lineTo(x2, y2)
                        gear.lineTo(x3, y3)
                        gear.lineTo(x4, y4)
                    }
                    gear.close()
                    canvas.drawPath(gear, strokePaint)
                }
                Icon.MORE -> {
                    val r = 1.6f * s
                    canvas.drawCircle(12f * s, 6f * s, r, fillPaint)
                    canvas.drawCircle(12f * s, 12f * s, r, fillPaint)
                    canvas.drawCircle(12f * s, 18f * s, r, fillPaint)
                }
                Icon.CLOSE -> {
                    canvas.drawLine(7f * s, 7f * s, 17f * s, 17f * s, strokePaint)
                    canvas.drawLine(17f * s, 7f * s, 7f * s, 17f * s, strokePaint)
                }
                Icon.SEARCH -> {
                    canvas.drawCircle(10.8f * s, 10.8f * s, 5.8f * s, strokePaint)
                    canvas.drawLine(15.2f * s, 15.2f * s, 19.2f * s, 19.2f * s, strokePaint)
                }
                Icon.LAYERS -> {
                    val top = Path().apply {
                        moveTo(12f * s, 4.5f * s)
                        lineTo(20f * s, 9f * s)
                        lineTo(12f * s, 13.5f * s)
                        lineTo(4f * s, 9f * s)
                        close()
                    }
                    val mid = Path().apply {
                        moveTo(4f * s, 13f * s)
                        lineTo(12f * s, 17.5f * s)
                        lineTo(20f * s, 13f * s)
                    }
                    val bot = Path().apply {
                        moveTo(4f * s, 16.8f * s)
                        lineTo(12f * s, 21f * s)
                        lineTo(20f * s, 16.8f * s)
                    }
                    canvas.drawPath(top, strokePaint)
                    canvas.drawPath(mid, strokePaint)
                    canvas.drawPath(bot, strokePaint)
                }
                Icon.PLUS -> {
                    canvas.drawLine(12f * s, 5.5f * s, 12f * s, 18.5f * s, strokePaint)
                    canvas.drawLine(5.5f * s, 12f * s, 18.5f * s, 12f * s, strokePaint)
                }
                Icon.INCOGNITO -> {
                    // Brim
                    canvas.drawLine(3.5f * s, 12.2f * s, 20.5f * s, 12.2f * s, strokePaint)
                    // Crown
                    val hat = Path().apply {
                        moveTo(6.5f * s, 12.2f * s)
                        lineTo(8.3f * s, 6.2f * s)
                        lineTo(12f * s, 7.2f * s)
                        lineTo(15.7f * s, 6.2f * s)
                        lineTo(17.5f * s, 12.2f * s)
                    }
                    canvas.drawPath(hat, strokePaint)
                    // Glasses
                    canvas.drawCircle(8.4f * s, 16.6f * s, 2.7f * s, strokePaint)
                    canvas.drawCircle(15.6f * s, 16.6f * s, 2.7f * s, strokePaint)
                    canvas.drawLine(11.1f * s, 16.4f * s, 12.9f * s, 16.4f * s, strokePaint)
                }
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Pill background drawable with hairline border for floating controls. */
    fun pillBg(kit: QuickPanelUiKit, fill: Int, border: Int, radiusDp: Int = 22): Drawable =
        kit.rippleBg(kit.borderedBg(fill, border, radiusDp, 1), radiusDp)

    /** Solid rounded dot indicator (e.g. active translation state on floating pill). */
    fun dotView(context: Context, kit: QuickPanelUiKit, color: Int, sizeDp: Int = 7): View {
        val sz = kit.dpToPx(sizeDp)
        return View(context).apply {
            background = object : Drawable() {
                private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
                override fun draw(canvas: Canvas) {
                    val r = RectF(bounds)
                    canvas.drawOval(r, p)
                }
                override fun setAlpha(alpha: Int) { p.alpha = alpha }
                override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter }
                @Deprecated("Deprecated in Java")
                override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
            }
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }
    }

    /** Matches `FloatingButtonController.labelForLanguage` so Browser & Overlay use identical symbols. */
    fun sourceLanguageSymbol(prefCode: String?): String = when (prefCode?.uppercase()) {
        "EN" -> "A"
        "CN" -> "中"
        "KR" -> "한"
        else -> "あ"
    }

    /**
     * Calm, distraction-free toolbar toggle pill for inline web translation:
     * - OFF: muted dark pill with the source language symbol (`あ` / `A` / `中`).
     * - ON (idle or translating): keeps the steady symbol on a dark tinted surface with a calm
     *   blue border + steady `5dp` corner dot so the user ALWAYS knows auto-translate is ON
     *   without flashing bright white fills or jumping `1/5 -> 2/5` counters above the manga page.
     * Detailed progress is shown quietly on [PreloadProgressStripView] along the toolbar bottom edge.
     */
    class InlineProgressPillView(
        context: Context,
        private val kit: QuickPanelUiKit,
        private val radiusDp: Int = 16
    ) : FrameLayout(context) {

        private val dp = kit.dpToPx
        private val label = TextView(context)
        private val statusDot = View(context)
        private val borderOverlay = View(context)
        private val trackDrawable = GradientDrawable()
        private val borderDrawable = GradientDrawable()
        private val dotDrawable = GradientDrawable()

        private var modeKey = 0 // 0=disabled, 1=active busy, 2=active idle
        private var lastLangSymbol = "あ"

        companion object {
            const val ACCENT_DOT = 0xFF60A5FA.toInt()
            const val ACCENT_FILL_BG = 0x1F60A5FA.toInt()
            const val ACCENT_BORDER = 0x8060A5FA.toInt()
        }

        var text: CharSequence?
            get() = label.text
            set(value) {
                label.text = value
            }

        init {
            val radiusPx = dp(radiusDp).toFloat()
            trackDrawable.cornerRadius = radiusPx
            borderDrawable.cornerRadius = radiusPx
            borderDrawable.setColor(Color.TRANSPARENT)
            dotDrawable.shape = GradientDrawable.OVAL
            dotDrawable.setColor(ACCENT_DOT)

            background = trackDrawable
            foreground = kit.rippleBg(null, radiusDp)
            isClickable = true
            isFocusable = true
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = minOf(dp(radiusDp).toFloat(), view.height / 2f)
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }

            label.gravity = Gravity.CENTER
            label.isSingleLine = true
            label.setTextColor(kit.MUTED_FG)
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            label.typeface = Typeface.DEFAULT_BOLD
            label.setPadding(dp(11), dp(2), dp(11), dp(2))
            label.minWidth = dp(38)
            addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

            borderOverlay.background = borderDrawable
            addView(borderOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

            statusDot.background = dotDrawable
            statusDot.visibility = View.GONE
            val dotPx = dp(5).coerceAtLeast(4)
            addView(
                statusDot,
                LayoutParams(dotPx, dotPx, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(4)
                    marginEnd = dp(5)
                }
            )

            applyVisuals()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val hMode = MeasureSpec.getMode(heightMeasureSpec)
            val hSize = MeasureSpec.getSize(heightMeasureSpec)
            val targetH = if (hMode == MeasureSpec.EXACTLY) hSize else dp(32)

            val maxW = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                dp(64)
            } else {
                MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(dp(64))
            }
            label.measure(
                MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY)
            )

            val contentW = maxOf(label.measuredWidth, minimumWidth, dp(38))
            val finalW = resolveSize(contentW, widthMeasureSpec).coerceAtMost(dp(64))
            val finalH = resolveSize(targetH, heightMeasureSpec)

            val exactW = MeasureSpec.makeMeasureSpec(finalW, MeasureSpec.EXACTLY)
            val exactH = MeasureSpec.makeMeasureSpec(finalH, MeasureSpec.EXACTLY)
            borderOverlay.measure(exactW, exactH)

            val dotPx = dp(5).coerceAtLeast(4)
            val exactDot = MeasureSpec.makeMeasureSpec(dotPx, MeasureSpec.EXACTLY)
            statusDot.measure(exactDot, exactDot)
            setMeasuredDimension(finalW, finalH)
        }

        fun setLabelTextSizeSp(sp: Float) {
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }

        fun setLabelPadding(left: Int, top: Int, right: Int, bottom: Int) {
            label.setPadding(left, top, right, bottom)
        }

        fun setLabelMinWidth(minW: Int) {
            minimumWidth = minW
            label.minWidth = minW
        }

        fun updateState(
            enabled: Boolean,
            done: Int,
            total: Int,
            busy: Boolean,
            itemProgress: Float,
            langSymbol: String = lastLangSymbol
        ) {
            lastLangSymbol = langSymbol
            if (label.text?.toString() != langSymbol) {
                text = langSymbol
            }

            val nextMode = when {
                !enabled -> 0
                busy -> 1
                else -> 2
            }
            val changed = nextMode != modeKey
            modeKey = nextMode

            val pct = (InlineWebProtocol.clampProgress(itemProgress) * 100f).toInt().coerceIn(0, 100)
            contentDescription = when (nextMode) {
                0 -> "Bật dịch tự động"
                1 -> if (total > 0) "Đang dịch $done/$total ($pct%)" else "Đang dịch ($pct%)"
                else -> if (total > 0) "Đã bật dịch tự động ($done/$total)" else "Đã bật dịch tự động"
            }

            if (changed) applyVisuals()
        }

        private fun applyVisuals() {
            val strokePx = dp(1).coerceAtLeast(1)
            if (modeKey == 0) {
                trackDrawable.setColor(kit.SECONDARY)
                borderDrawable.setStroke(strokePx, kit.HANDLE)
                label.setTextColor(kit.MUTED_FG)
                statusDot.visibility = View.GONE
            } else {
                trackDrawable.setColor(ACCENT_FILL_BG)
                borderDrawable.setStroke(strokePx, ACCENT_BORDER)
                label.setTextColor(kit.CARD_FG)
                statusDot.visibility = View.VISIBLE
            }
            invalidate()
        }
    }

    /**
     * Ultra-slim 5-slot strip centered on the current page (`[prev2, prev1, current, next1, next2]`),
     * occupying 20% of the toolbar width. Background preloading still translates 5 pages ahead.
     */
    class PreloadProgressStripView(
        context: Context,
        private val kit: QuickPanelUiKit,
        private val maxSegments: Int = 5
    ) : View(context) {

        private val dp = kit.dpToPx
        private val gapPx = dp(3).toFloat()
        private val emptyTrackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x20A1A1AA // very subtle slot outline so middle=current is clear
        }
        private val sideDonePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB0A1A1AA.toInt() // calm matte gray for prev/next ready pages
        }
        private val currentDonePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6D4D4D8.toInt() // slightly crisper neutral gray for the center current page
        }
        private val activePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFA1A1AA.toInt() // fades alpha 0 -> 0xCC (transparent -> soft gray)
        }

        private var slots: List<InlineStripSlot> = InlineWebProtocol.buildCenteredStripSlots(0, false, 0f, 0, 0f)
        private var targetActiveProgress = 0f
        private var displayActiveProgress = 0f
        private var activeSlotIndex = -1
        private var anim: ValueAnimator? = null

        fun updateSlots(enabled: Boolean, nextSlots: List<InlineStripSlot>, busy: Boolean) {
            if (!enabled) {
                anim?.cancel()
                anim = null
                activeSlotIndex = -1
                displayActiveProgress = 0f
                targetActiveProgress = 0f
                visibility = GONE
                return
            }
            visibility = VISIBLE

            val normalized = if (nextSlots.size == maxSegments) {
                nextSlots
            } else {
                InlineWebProtocol.buildCenteredStripSlots(0, false, 0f, 0, 0f)
            }
            val nextActiveIdx = if (busy) {
                normalized.indexOfFirst { !it.filled && it.progress > 0.005f }
            } else -1
            val nextTarget = if (nextActiveIdx >= 0) {
                InlineWebProtocol.clampProgress(normalized[nextActiveIdx].progress)
            } else 0f

            val snap = nextActiveIdx != activeSlotIndex || !isAttachedToWindow
            slots = normalized
            activeSlotIndex = nextActiveIdx
            targetActiveProgress = nextTarget

            if (snap) {
                anim?.cancel()
                anim = null
                displayActiveProgress = nextTarget
                invalidate()
            } else if (nextActiveIdx >= 0 && abs(nextTarget - displayActiveProgress) >= 0.004f) {
                anim?.cancel()
                val start = displayActiveProgress
                anim = ValueAnimator.ofFloat(start, nextTarget).apply {
                    duration = 180L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { va ->
                        displayActiveProgress = va.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                invalidate()
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val count = slots.size
            if (w <= 0f || h <= 0f || count <= 0) return

            // Narrow to 20% of toolbar width, centered horizontally
            val barW = (w * 0.20f).coerceAtLeast(dp(44).toFloat()).coerceAtMost(w)
            val startX = (w - barW) * 0.5f
            val totalGap = gapPx * (count - 1)
            val segW = ((barW - totalGap) / count).coerceAtLeast(1f)
            val sideInset = if (h > dp(3).toFloat()) (h - dp(3).toFloat()) * 0.5f else 0f

            for (i in 0 until count) {
                val slot = slots[i]
                val left = startX + i * (segW + gapPx)
                val right = (left + segW).coerceAtMost(startX + barW)
                val top = if (slot.isCurrent) 0f else sideInset
                val bottom = if (slot.isCurrent) h else (h - sideInset)
                val r = ((bottom - top) * 0.5f).coerceAtLeast(0.5f)

                canvas.drawRoundRect(left, top, right, bottom, r, r, emptyTrackPaint)
                if (slot.filled) {
                    canvas.drawRoundRect(
                        left, top, right, bottom, r, r,
                        if (slot.isCurrent) currentDonePaint else sideDonePaint
                    )
                } else if (i == activeSlotIndex && displayActiveProgress > 0.005f) {
                    val p = displayActiveProgress.coerceIn(0f, 1f)
                    val maxAlpha = if (slot.isCurrent) 0xE6 else 0xCC
                    activePaint.color = if (slot.isCurrent) 0xFFD4D4D8.toInt() else 0xFFA1A1AA.toInt()
                    activePaint.alpha = (p * maxAlpha).toInt().coerceIn(0, maxAlpha)
                    val fillRight = (left + segW * p).coerceAtMost(right)
                    canvas.drawRoundRect(left, top, fillRight, bottom, r, r, activePaint)
                }
            }
        }

        override fun onDetachedFromWindow() {
            anim?.cancel()
            anim = null
            super.onDetachedFromWindow()
        }
    }
}
