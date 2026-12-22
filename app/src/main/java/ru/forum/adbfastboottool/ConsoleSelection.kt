package ru.forum.adbfastboottool

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import androidx.core.graphics.withTranslation
import androidx.recyclerview.widget.RecyclerView

/** Select across virtualized rows without creating a second full transcript view. */
internal class ConsoleSelection(
    private val list: RecyclerView,
    private val adapter: ConsoleLogAdapter,
    private val copy: (String) -> Unit,
    private val session: () -> Any?,
    private val paste: () -> Unit,
    private val resume: () -> Unit,
) : RecyclerView.ItemDecoration() {
    private data class Mark(val row: Int, val offset: Int) : Comparable<Mark> {
        override fun compareTo(other: Mark) = if (row == other.row) offset.compareTo(other.offset)
            else row.compareTo(other.row)
    }

    private var start = Mark(0, 0)
    private var end = start
    private var anchor: Mark? = null
    private var mode: ActionMode? = null
    val active get() = mode != null
    private val density = list.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(list.context).scaledTouchSlop
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = list.context.getColor(R.color.accent) }
    private val path = Path()
    private val first = PointF()
    private val last = PointF()
    private var downX = 0f
    private var downY = 0f
    private var x = 0f
    private var y = 0f
    private var initial = false

    init {
        list.addItemDecoration(this)
        adapter.startSelection = ::begin
    }

    private fun begin(row: TextView): Boolean {
        val index = list.getChildAdapterPosition(row)
        if (active || index < 0 || row.text.isEmpty()) return active
        list.stopScroll()
        val text = row.text
        val at = row.getOffsetForPosition(downX - row.left, downY - row.top).coerceIn(0, text.lastIndex)
        var a = if (text[at].isWhitespace() && at > 0) at - 1 else at
        var b = a + 1
        while (a > 0 && !text[a - 1].isWhitespace()) a--
        while (b < text.length && !text[b].isWhitespace()) b++
        start = Mark(index, a)
        end = Mark(index, b)
        first.set(-1000f, -1000f)
        last.set(-1000f, -1000f)
        val owner = session()
        mode = list.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                menu.add(0, android.R.id.selectAll, 1, android.R.string.selectAll)
                menu.add(0, android.R.id.paste, 2, android.R.string.paste)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    android.R.id.copy -> { copy(selectedText()); mode.finish() }
                    android.R.id.selectAll -> selectAll()
                    android.R.id.paste -> {
                        mode.finish()
                        if (session() === owner) paste()
                    }
                    else -> return false
                }
                return true
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val top = (downY.toInt() - row.lineHeight).coerceIn(0, list.height)
                outRect.set(0, top, list.width, minOf(list.height, top + 2 * row.lineHeight))
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                this@ConsoleSelection.mode = null
                anchor = null
                initial = false
                list.removeCallbacks(scroll)
                list.invalidate()
                list.post { if (list.isAttachedToWindow) resume() }
            }
        }, ActionMode.TYPE_FLOATING)
        initial = active
        list.invalidate()
        return active
    }

    fun finish(): Boolean {
        val action = mode ?: return false
        action.finish()
        return true
    }

    fun selectAll() {
        if (!active) return
        start = Mark(0, 0)
        val index = adapter.itemCount - 1
        end = Mark(index, adapter.displayedLine(index).length)
        list.invalidate()
    }

    fun selectedText(): String = buildString {
        for (i in start.row..end.row) {
            if (i > start.row) append('\n')
            val line = adapter.displayedLine(i)
            append(line, if (i == start.row) start.offset else 0, if (i == end.row) end.offset else line.length)
        }
    }

    private val scroll = object : Runnable {
        override fun run() {
            if (!active || anchor == null) return
            val edge = minOf(list.height / 4f, density * 24)
            val direction = when {
                y < edge -> -1
                y > list.height - edge -> 1
                else -> return
            }
            if (!list.canScrollVertically(direction)) return
            list.scrollBy(0, (direction * density * 6).toInt())
            extend()
            list.postOnAnimation(this)
        }
    }

    private fun extend() {
        val fixed = anchor ?: return
        val row = list.findChildViewUnder(
            x.coerceIn(list.paddingLeft.toFloat(), (list.width - list.paddingRight - 1).coerceAtLeast(list.paddingLeft).toFloat()),
            y.coerceIn(list.paddingTop.toFloat(), (list.height - 1).coerceAtLeast(list.paddingTop).toFloat())
        ) as? TextView ?: return
        val index = list.getChildAdapterPosition(row)
        if (index < 0) return
        val mark = Mark(index, row.getOffsetForPosition(x - row.left, y - row.top).coerceIn(0, row.length()))
        if (mark == fixed) return
        start = minOf(fixed, mark)
        end = maxOf(fixed, mark)
        list.invalidate()
    }

    // The list is the first child of InlineConsoleLayout at (0, 0).
    fun touch(event: MotionEvent): Boolean {
        x = event.x
        y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                if (!active) return false
                initial = false
                val l = android.graphics.PointF.length(x - first.x, y - first.y)
                val r = android.graphics.PointF.length(x - last.x, y - last.y)
                if (minOf(l, r) > 24 * density) {
                    finish()
                    return false
                }
                anchor = if (l < r) end else start
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active) return false
                if (initial && anchor == null && (kotlin.math.abs(x - downX) > slop ||
                        kotlin.math.abs(y - downY) > slop)) {
                    anchor = if (y < downY - slop || (y <= downY + slop && x < downX)) end else start
                }
                if (anchor != null) {
                    mode?.hide(200)
                    extend()
                    list.removeCallbacks(scroll)
                    list.postOnAnimation(scroll)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val consumed = anchor != null && !initial
                if (anchor != null) {
                    downY = y
                    mode?.invalidateContentRect()
                }
                list.removeCallbacks(scroll)
                anchor = null
                initial = false
                // Give a long-pressed TextView its original release.
                return consumed
            }
        }
        return anchor != null
    }

    override fun onDrawOver(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (!active) return
        first.set(-1000f, -1000f)
        last.set(-1000f, -1000f)
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as? TextView ?: continue
            val index = list.getChildAdapterPosition(row)
            if (index !in start.row..end.row) continue
            val layout = row.layout ?: continue
            val a = if (index == start.row) start.offset else 0
            val b = if (index == end.row) end.offset else row.length()
            val left = (row.left + row.totalPaddingLeft).toFloat()
            val top = (row.top + row.totalPaddingTop).toFloat()
            layout.getSelectionPath(a, b, path)
            paint.alpha = 80
            canvas.withTranslation(left, top) { drawPath(path, paint) }
            if (index == start.row) first.set(left + layout.getPrimaryHorizontal(a),
                top + layout.getLineTop(layout.getLineForOffset(a)) + 3 * density)
            if (index == end.row) last.set(left + layout.getPrimaryHorizontal(b),
                top + layout.getLineBottom(layout.getLineForOffset(b)) - 3 * density)
        }
        paint.alpha = 255
        canvas.drawCircle(first.x, first.y, 6 * density, paint)
        canvas.drawCircle(last.x, last.y, 6 * density, paint)
    }
}
