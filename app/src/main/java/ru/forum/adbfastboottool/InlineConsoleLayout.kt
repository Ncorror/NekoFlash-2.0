package ru.forum.adbfastboottool

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import kotlin.math.min

/** The editor follows short output immediately. Only the transcript scrolls once full.
 * Keep the editor out of RecyclerView recycling so rotation/IME layout never recycles a draft. */
internal class InlineConsoleLayout(context: Context, attrs: AttributeSet) : ViewGroup(context, attrs) {
    private val prompt by lazy { findViewById<TextView>(R.id.terminalPrompt) }
    private val editor by lazy { findViewById<PtyInputEditText>(R.id.etCommand) }

    var selection: ConsoleSelection? = null
    var hasSelection: () -> Boolean = { false }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    var zoom: ((Float) -> Unit)? = null
    private var pinching = false
    private var span = 0f
    private fun distance(event: MotionEvent) = kotlin.math.hypot(
        event.getX(1) - event.getX(0), event.getY(1) - event.getY(0)
    )

    private var candidate = false
    private var startX = 0f
    private var startY = 0f

    // Selectable output rows own their touch streams. Observe a tap without
    // intercepting drags, long presses, selection handles or editor gestures.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pinching = false
        if (!pinching && event.actionMasked == MotionEvent.ACTION_POINTER_DOWN &&
            event.pointerCount == 2 && selection?.active != true && zoom != null) {
            candidate = false
            pinching = true
            span = distance(event)
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        if (pinching) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (event.pointerCount == 2) {
                    val current = distance(event)
                    val step = maxOf(slop * 2f, span * 0.09f)
                    if (kotlin.math.abs(current - span) >= step) {
                        zoom?.invoke(if (current > span) 1f else -1f)
                        span = current
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pinching = false
            }
            return true
        }
        if (selection?.touch(event) == true) {
            candidate = false
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                candidate = startY < getChildAt(0).bottom && !hasSelection()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> candidate = false
        }
        if (candidate && (kotlin.math.abs(event.x - startX) > slop ||
                kotlin.math.abs(event.y - startY) > slop ||
                event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout())) candidate = false
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && candidate) {
            candidate = false
            post { if (isShown && !hasSelection()) performClick() }
        }
        return handled
    }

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
        val status = getChildAt(2)
        val available = (height - input.measuredHeight).coerceAtLeast(0)
        if (status.isVisible) {
            status.measure(exact, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
        }
        val room = available - if (status.isVisible) status.measuredHeight else 0
        getChildAt(0).measure(exact, MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST))
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val output = getChildAt(0)
        val input = getChildAt(1)
        var h = output.measuredHeight
        output.layout(0, 0, width, h)
        val status = getChildAt(2)
        if (status.isVisible) {
            status.layout(0, h, width, h + status.measuredHeight)
            h += status.measuredHeight
        }
        input.layout(0, h, width, h + input.measuredHeight)
    }
}
