package ru.forum.adbfastboottool

import android.content.res.ColorStateList
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import kotlin.math.roundToInt

/** Keep the diagnostic separate from the selected value and the operation's admission state. */
internal fun TextView.selectionFeedback(
    detail: CharSequence?, title: Int? = null, picker: View? = null, rejectedName: String? = null
) {
    val group = parent as LinearLayout
    val heading = group.getChildAt(0) as TextView
    val visible = !detail.isNullOrEmpty()
    val problem = visible && title != null
    val block = if (visible) View.VISIBLE else View.GONE
    group.visibility = block
    visibility = block
    heading.visibility = if (problem) View.VISIBLE else View.GONE
    if (text.toString() != detail?.toString().orEmpty()) text = detail
    if (problem) {
        val label = context.getString(requireNotNull(title))
        val caption = if (rejectedName == null) label else context.getString(R.string.selection_named, label, rejectedName)
        if (heading.text != caption) heading.text = caption
    } else if (heading.text.isNotEmpty()) heading.text = null
    val color = if (problem) R.color.selection_error else R.color.text_secondary
    setTextColor(context.getColor(color))
    if (problem != (group.background != null)) {
        group.setBackgroundResource(if (problem) R.drawable.bg_selection_error else 0)
        val padding = if (problem) (12 * resources.displayMetrics.density).roundToInt() else 0
        group.setPadding(padding, padding, padding, padding)
    }
    (picker as? MaterialButton)?.strokeColor = ColorStateList.valueOf(
        context.getColor(if (problem) R.color.selection_error else R.color.stroke)
    )
}
