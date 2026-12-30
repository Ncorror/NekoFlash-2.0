package ru.forum.adbfastboottool

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat

/** Keep the standard list, button callbacks and cancellation semantics of native alerts. */
internal fun AlertDialog.Builder.createPanel(
    title: CharSequence,
    icon: Int,
    canClose: Boolean = true
): AlertDialog {
    val ui = ConnectionUi(context)
    val dialog = create()
    val header = ui.header(title, icon) { dialog.cancel() }
    header.setPaddingRelative(ui.dp(16), ui.dp(8), ui.dp(10), 0)
    header.minimumHeight = ui.dp(56)
    if (!canClose) header.findViewById<View>(R.id.connectionClose).visibility = View.GONE
    dialog.setCustomTitle(header)
    return dialog
}

internal fun AlertDialog.Builder.showPanel(title: CharSequence, icon: Int) =
    createPanel(title, icon).also { it.show() }

/** A fixed header, one scrolling body, and an optional primary action. */
internal class AppPanel(private val context: Context, title: Int, icon: Int, private val compact: Boolean = false) {
    private val ui = ConnectionUi(context)
    private fun dp(value: Int) = ui.dp(value)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val root = column()
    private val body = column()
    private val dialog = ui.dialog().setView(root).create()

    init {
        root.setPaddingRelative(dp(16), dp(6), dp(16), dp(12))
        root.addView(ui.header(title, icon) { dialog.cancel() })
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body)
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        body.setPaddingRelative(0, dp(2), 0, dp(4))
    }

    private fun textView(value: CharSequence, size: Float, color: Int, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(context.getColor(color))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun setView(content: View) {
        body.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
    }

    fun text(message: CharSequence) = setView(textView(message, 14f, R.color.text_secondary))

    fun section(label: Int) = setView(textView(context.getText(label), 13f, R.color.accent, true).apply {
        setPaddingRelative(dp(2), dp(8), 0, 0)
        ViewCompat.setAccessibilityHeading(this, true)
    })

    fun info(title: CharSequence, detail: CharSequence, color: Int = R.color.text_secondary) {
        setView(column().apply {
            setBackgroundResource(R.drawable.bg_panel_inset)
            setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
            addView(textView(title, 14f, R.color.text_primary, true))
            addView(textView(detail, 14f, color).apply {
                setPaddingRelative(0, dp(3), 0, 0)
            })
        })
    }

    fun row(
        label: CharSequence,
        icon: Int,
        detail: CharSequence? = null,
        destructive: Boolean = false,
        iconSizeDp: Int = 20,
        click: () -> Unit
    ) {
        val tint = if (destructive) R.color.log_error else R.color.accent
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (compact) {
                minimumHeight = dp(48)
                val feedback = android.util.TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, feedback, true)) {
                    setBackgroundResource(feedback.resourceId)
                }
                setPaddingRelative(dp(2), dp(8), 0, dp(8))
            } else {
                minimumHeight = dp(52)
                setBackgroundResource(R.drawable.bg_panel_row)
                setPaddingRelative(dp(12), dp(10), dp(8), dp(10))
            }
            isFocusable = true
            setOnClickListener {
                if (dialog.isShowing) {
                    dialog.dismiss()
                    click()
                }
            }
        }
        fun image(res: Int, color: Int) = ImageView(context).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(context.getColor(color))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(image(icon, tint), LinearLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp)))
        row.addView(column().apply {
            setPaddingRelative(dp(10), 0, dp(4), 0)
            addView(textView(label, 15f, if (destructive) tint else R.color.text_primary, !compact))
            if (!detail.isNullOrBlank()) addView(textView(detail, 13f, R.color.text_secondary).apply {
                setPaddingRelative(0, dp(3), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(image(R.drawable.ic_arrow_right, R.color.text_muted), LinearLayout.LayoutParams(dp(18), dp(18)))
        if (compact) body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) else setView(row)
    }

    fun disclosure(label: Int, content: CharSequence, onFirstOpen: ((TextView) -> Unit)? = null) {
        var opened = false
        val detail = textView(content, 14f, R.color.text_secondary).apply {
            visibility = View.GONE
            setPaddingRelative(dp(4), 0, dp(4), dp(6))
            setTextIsSelectable(true)
        }
        val toggle = ui.action(label, icon = R.drawable.ic_expand_more) {}
        ViewCompat.setStateDescription(toggle, context.getText(R.string.panel_collapsed))
        toggle.setOnClickListener {
            val expand = detail.visibility != View.VISIBLE
            if (expand && !opened) {
                opened = true
                onFirstOpen?.invoke(detail)
            }
            detail.visibility = if (expand) View.VISIBLE else View.GONE
            toggle.setIconResource(if (expand) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
            toggle.isSelected = expand
            ViewCompat.setStateDescription(toggle, context.getText(
                if (expand) R.string.panel_expanded else R.string.panel_collapsed
            ))
        }
        setView(toggle)
        setView(detail)
    }

    fun primary(label: Int, icon: Int, click: () -> Unit) {
        val action = ui.action(label, primary = true, icon = icon) {
            if (dialog.isShowing) {
                dialog.dismiss()
                click()
            }
        }
        // Keep the body usable on short displays with very large text.
        val config = context.resources.configuration
        if (config.screenHeightDp / config.fontScale < 280) setView(action) else root.addView(action)
    }

    fun show() = dialog.also { it.show() }
}
