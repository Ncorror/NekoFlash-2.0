package ru.forum.adbfastboottool

import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import kotlin.math.roundToInt

internal enum class SelectionFeedbackSeverity(val color: Int) {
    INFO(R.color.text_secondary),
    CHECKING(R.color.text_secondary),
    WARNING(R.color.log_warning),
    ERROR(R.color.selection_error),
    SUCCESS(R.color.log_success)
}

/** A rendering snapshot only; never owns a selection, validation or operation. */
private class SelectionFeedbackBinding(private val group: ViewGroup) {
    private val background = group.background
    private val start = group.paddingStart
    private val top = group.paddingTop
    private val end = group.paddingEnd
    private val bottom = group.paddingBottom
    private var framed = false
    private var picker: MaterialButton? = null
    private var originalStroke: ColorStateList? = null

    fun frame(error: Boolean) {
        if (framed == error) return
        framed = error
        if (error) group.setBackgroundResource(R.drawable.bg_selection_error)
        else group.background = background
        val minimum = if (error) (12 * group.resources.displayMetrics.density).roundToInt() else 0
        group.setPaddingRelative(maxOf(start, minimum), maxOf(top, minimum),
            maxOf(end, minimum), maxOf(bottom, minimum))
    }

    fun picker(candidate: MaterialButton?, tint: Int?) {
        if (picker !== candidate) {
            picker?.strokeColor = originalStroke
            picker = candidate
            originalStroke = candidate?.strokeColor
        }
        candidate ?: return
        val desired = tint?.let { ColorStateList.valueOf(it) } ?: originalStroke
        if (candidate.strokeColor != desired) candidate.strokeColor = desired
    }
}

/** The group explicitly includes selection_heading; a standalone detail has a safe fallback. */
internal fun TextView.selectionFeedback(
    detail: CharSequence?,
    title: Int? = null,
    picker: View? = null,
    rejectedName: String? = null,
    severity: SelectionFeedbackSeverity = if (title == null) SelectionFeedbackSeverity.INFO
        else SelectionFeedbackSeverity.ERROR
) {
    val visible = !detail.isNullOrEmpty()
    val block = if (visible) View.VISIBLE else View.GONE
    val effectiveSeverity = if (visible) severity else SelectionFeedbackSeverity.INFO
    val color = context.getColor(effectiveSeverity.color)
    val group = parent as? ViewGroup
    val heading = group?.let { container ->
        (0 until container.childCount).asSequence().map(container::getChildAt)
            .firstOrNull { it.id == R.id.selectionHeading } as? TextView
    }
    val caption = if (visible && title != null) {
        val label = context.getString(title)
        if (rejectedName.isNullOrEmpty()) label
        else context.getString(R.string.selection_named, label, rejectedName)
    } else null

    if (text.toString() != detail?.toString().orEmpty()) text = detail
    if (currentTextColor != color) setTextColor(color)
    if (visibility != block) visibility = block
    if (group == null || heading == null) {
        val description = caption?.let { context.getString(R.string.selection_named, it, detail) }
        if (contentDescription?.toString() != description) contentDescription = description
        if (accessibilityLiveRegion != View.ACCESSIBILITY_LIVE_REGION_POLITE)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        return
    }
    val binding = (heading.tag as? SelectionFeedbackBinding) ?: SelectionFeedbackBinding(group).also {
        heading.tag = it
        ViewCompat.setAccessibilityHeading(heading, true)
    }
    if (heading.text.toString() != caption.orEmpty()) heading.text = caption
    val headingVisibility = if (caption != null) View.VISIBLE else View.GONE
    if (heading.visibility != headingVisibility) heading.visibility = headingVisibility
    if (heading.currentTextColor != color) heading.setTextColor(color)
    val warningIcon = effectiveSeverity == SelectionFeedbackSeverity.ERROR || effectiveSeverity == SelectionFeedbackSeverity.WARNING
    val hasIcon = heading.compoundDrawablesRelative[0] != null
    if (hasIcon != warningIcon) heading.setCompoundDrawablesRelativeWithIntrinsicBounds(
        if (warningIcon) R.drawable.ic_panel_warning else 0, 0, 0, 0)
    val iconTint = ColorStateList.valueOf(color)
    if (heading.compoundDrawableTintList != iconTint) heading.compoundDrawableTintList = iconTint
    binding.frame(effectiveSeverity == SelectionFeedbackSeverity.ERROR)
    binding.picker(picker as? MaterialButton, color.takeIf { warningIcon })
    if (group.accessibilityLiveRegion != View.ACCESSIBILITY_LIVE_REGION_POLITE)
        group.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    if (group.visibility != block) group.visibility = block
}
