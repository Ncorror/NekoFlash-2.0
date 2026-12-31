package ru.forum.adbfastboottool

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Shared connection controls follow the current activity theme, including the light palette. */
internal class ConnectionUi(private val context: Context) {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun dialog() = MaterialAlertDialogBuilder(context)
        .setBackground(AppCompatResources.getDrawable(context, R.drawable.bg_connection_dialog))
        .setBackgroundInsetStart(dp(12)).setBackgroundInsetEnd(dp(12))
        .setBackgroundInsetTop(dp(12)).setBackgroundInsetBottom(dp(12))

    fun label(resource: Int) = TextView(context).apply {
        setText(resource)
        textSize = 14f
        setTextColor(context.getColor(R.color.text_secondary))
        setLineSpacing(dp(2).toFloat(), 1f)
        setPaddingRelative(0, dp(4), 0, dp(8))
    }

    fun iconButton(icon: Int, description: Int, click: () -> Unit) =
        AppCompatImageButton(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setImageResource(icon)
            contentDescription = context.getString(description)
            tooltipText = contentDescription
            setBackgroundResource(R.drawable.bg_connection_icon)
            setOnClickListener { click() }
        }

    fun header(title: Int, icon: Int, close: () -> Unit): LinearLayout = header(context.getText(title), icon, close)

    fun header(title: CharSequence, icon: Int, close: () -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(context).apply {
            text = title
            setTextColor(context.getColor(R.color.text_primary))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            compoundDrawableTintList = ColorStateList.valueOf(context.getColor(R.color.accent))
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(iconButton(R.drawable.ic_close, R.string.close_upper, close).apply {
            id = R.id.connectionClose
        })
    }

    /** Secondary actions share a 48dp touch target without a stack of outlined cards. */
    fun menuAction(label: Int, icon: Int = 0, click: () -> Unit) =
        action(label, icon = icon, click = click).apply {
            strokeWidth = 0
            insetTop = 0
            insetBottom = 0
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPaddingRelative(dp(4), dp(8), dp(4), dp(8))
            if (icon != 0) {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                iconGravity = MaterialButton.ICON_GRAVITY_START
                iconTint = ColorStateList.valueOf(context.getColor(R.color.accent))
                iconPadding = dp(12)
            }
        }

    fun action(label: Int, primary: Boolean = false, icon: Int = 0, click: () -> Unit) =
        MaterialButton(context, null, if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            setText(label)
            setAllCaps(false)
            letterSpacing = 0f
            minHeight = dp(56)
            minimumHeight = dp(56)
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            cornerRadius = dp(12)
            stateListAnimator = null
            elevation = 0f
            if (!primary) {
                strokeColor = ColorStateList.valueOf(context.getColor(R.color.stroke))
                setTextColor(context.getColorStateList(R.color.nf_action_tile_text))
            }
            if (icon != 0) {
                setIconResource(icon)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconSize = dp(20)
                iconTint = textColors
            }
            setOnClickListener { click() }
        }
}
