package ru.forum.adbfastboottool

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import kotlin.math.roundToInt

/** PTY-owned screen. UI and reader share the emulator, never the native descriptor. */
internal class VtScreen(reply: (ByteArray) -> Unit) {
    data class Grid(val columns: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)
    @Volatile var size = Grid(80, 24, 8, 16)
        private set
    @Volatile var redraw: (() -> Unit)? = null
    private val output = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) =
            reply(data.copyOfRange(offset, offset + count))
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        // Clipboard remains under the editor's control.
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }
    private val emulator = TerminalEmulator(output, size.columns, size.rows, size.cellWidth,
        size.cellHeight, 5000, object : TerminalSessionClient {})
    private var top = 0

    fun append(bytes: ByteArray, count: Int) {
        synchronized(this) {
            emulator.append(bytes, count)
            if (emulator.isAlternateBufferActive) top = 0
            else if (top < 0) scroll(-emulator.scrollCounter)
            emulator.clearScrollCounter()
        }
        redraw?.invoke()
    }

    @Synchronized fun resize(grid: Grid) {
        if (grid == size) return
        emulator.resize(grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
        size = grid
        scroll(0)
    }

    @Synchronized fun scroll(delta: Int) {
        top = (top + delta).coerceIn(-emulator.screen.activeTranscriptRows, 0)
    }

    @Synchronized fun text(): String = emulator.screen.transcriptText

    @Synchronized fun draw(renderer: TerminalRenderer, canvas: Canvas, context: Context) {
        val colors = emulator.mColors.mCurrentColors
        colors[TextStyle.COLOR_INDEX_FOREGROUND] = context.getColor(R.color.text_primary)
        colors[TextStyle.COLOR_INDEX_BACKGROUND] = context.getColor(R.color.bg_console)
        colors[TextStyle.COLOR_INDEX_CURSOR] = context.getColor(R.color.accent)
        renderer.render(emulator, canvas, top, -1, -1, -1, -1)
    }
}

internal class VtSurface(context: Context) : View(context) {
    var screen: VtScreen? = null
        private set
    private val refresh: () -> Unit = { postInvalidateOnAnimation() }
    private lateinit var renderer: TerminalRenderer
    private var pendingTap = false
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var remainder = 0f
        override fun onDown(e: MotionEvent): Boolean {
            remainder = 0f
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            pendingTap = true
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            performLongClick()
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            remainder += distanceY
            val rows = (remainder / renderer.fontLineSpacing).toInt()
            if (rows != 0) {
                remainder -= rows * renderer.fontLineSpacing
                screen?.scroll(rows)
                invalidate()
            }
            return true
        }
    }).apply { setOnDoubleTapListener(null) }

    init {
        visibility = GONE
        setBackgroundResource(R.color.bg_console)
    }

    fun bind(value: VtScreen?) {
        if (screen === value) return
        unsubscribe()
        screen = value
        visibility = if (value == null) GONE else VISIBLE
        if (isAttachedToWindow) value?.redraw = refresh
        fit()
        invalidate()
    }

    private fun unsubscribe() {
        screen?.let { if (it.redraw === refresh) it.redraw = null }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        screen?.redraw = refresh
    }

    override fun onDetachedFromWindow() {
        unsubscribe()
        super.onDetachedFromWindow()
    }

    fun font(pixels: Float) {
        renderer = TerminalRenderer(pixels.roundToInt(), Typeface.MONOSPACE)
        fit()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit()

    private fun fit() {
        val vt = screen ?: return
        if (width <= 0 || height <= 0 || !::renderer.isInitialized) return
        val w = renderer.fontWidth
        val h = renderer.fontLineSpacing
        vt.resize(VtScreen.Grid((width / w).toInt().coerceAtLeast(4),
            (height / h - 1).coerceAtLeast(4), w.roundToInt(), h))
    }

    override fun onDraw(canvas: Canvas) {
        screen?.draw(renderer, canvas, context)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        if (pendingTap) {
            pendingTap = false
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        screen?.scroll(Int.MAX_VALUE)
        invalidate()
        return super.performClick()
    }
}
