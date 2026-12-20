package ru.forum.adbfastboottool

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.min

/** The editor follows short output immediately. Only the transcript scrolls once full.
 * Keep the editor out of RecyclerView recycling so rotation/IME layout never recycles a draft. */
internal class InlineConsoleLayout(context: Context, attrs: AttributeSet) : ViewGroup(context, attrs) {
    private val prompt by lazy { findViewById<TextView>(R.id.terminalPrompt) }
    private val editor by lazy { findViewById<PtyInputEditText>(R.id.etCommand) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val exact = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val input = getChildAt(1)
        val line = editor.lineHeight.coerceAtLeast(1)
        val limit = min(6, (height / 2 / line).coerceAtLeast(1))
        if (editor.maxLines != limit) editor.maxLines = limit
        if (prompt.maxWidth != width / 3) prompt.maxWidth = width / 3
        input.measure(exact, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        val room = (height - input.measuredHeight).coerceAtLeast(0)
        getChildAt(0).measure(exact, MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST))
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val output = getChildAt(0)
        val input = getChildAt(1)
        val h = output.measuredHeight
        output.layout(0, 0, width, h)
        input.layout(0, h, width, h + input.measuredHeight)
    }
}
