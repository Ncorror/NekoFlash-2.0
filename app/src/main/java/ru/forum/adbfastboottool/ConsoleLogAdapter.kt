package ru.forum.adbfastboottool

import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.LayoutInflater
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.recyclerview.widget.RecyclerView

/**
 * Append-oriented renderer for the unified Console output.
 *
 * Each log entry is an independent RecyclerView row, so Android only lays out
 * the visible portion of a long session. The adapter keeps stable IDs and
 * exposes narrow mutation methods used by MainActivity's batched renderer.
 */
internal class ConsoleLogAdapter(
    initialTextSizeSp: Float,
    private val welcomeText: String?,
) : RecyclerView.Adapter<ConsoleLogAdapter.LineViewHolder>() {
    internal data class Item(
        val id: Long,
        val text: String,
        val tone: CompactLogRenderPolicy.Tone,
    )

    private val items = ArrayList<Item>()
    var startSelection: ((TextView) -> Boolean)? = null

    /** Same UTF-16 offsets as the rendered row, even when the row is recycled. */
    fun displayedLine(position: Int): String {
        val item = items[position]
        if (item.tone == CompactLogRenderPolicy.Tone.COMMAND) {
            val (prompt, body) = TerminalInput.displayCommand(item.text)
            return prompt + body
        }
        val value = item.text.removePrefix("> [Local] ")
        return if ('\u001B' in value) ansiPattern.replace(value, "") else value
    }
    private var nextId = 1L
    var textSizeSp = initialTextSizeSp
        set(value) {
            val normalized = value.coerceIn(9f, 20f)
            if (field == normalized) return
            field = normalized
            if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
        }

    init {
        setHasStableIds(true)
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].id

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_console_line, parent, false) as TextView
        view.setOnLongClickListener { startSelection?.invoke(view) == true }
        return LineViewHolder(view)
    }

    override fun onBindViewHolder(holder: LineViewHolder, position: Int) {
        holder.bind(items[position], textSizeSp)
    }

    fun replaceAll(lines: List<String>) {
        val previousSize = items.size
        if (previousSize > 0) {
            items.clear()
            notifyItemRangeRemoved(0, previousSize)
        }
        if (lines.isNotEmpty()) {
            items.addAll(lines.map(::newItem))
            notifyItemRangeInserted(0, lines.size)
        }
    }

    fun removeFirst(count: Int) {
        val actual = count.coerceIn(0, items.size)
        if (actual == 0) return
        items.subList(0, actual).clear()
        notifyItemRangeRemoved(0, actual)
    }

    fun append(lines: List<String>) {
        if (lines.isEmpty()) return
        val start = items.size
        items.addAll(lines.map(::newItem))
        notifyItemRangeInserted(start, lines.size)
    }


    private fun newItem(rawLine: String): Item {
        val formatted = CompactLogRenderPolicy.format(rawLine)
        return Item(
            id = nextId++,
            text = formatted.text,
            tone = formatted.tone,
        )
    }

    private object AnsiPalette {
        val light = intArrayOf(
            Color.rgb(40, 44, 52), Color.rgb(181, 47, 58), Color.rgb(35, 122, 67),
            Color.rgb(133, 90, 0), Color.rgb(44, 96, 146), Color.rgb(128, 84, 154),
            Color.rgb(23, 109, 130), Color.rgb(71, 85, 105),
        )
        val dark = intArrayOf(
            Color.rgb(155, 165, 181), Color.rgb(240, 110, 110), Color.rgb(80, 190, 120),
            Color.rgb(220, 180, 80), Color.rgb(90, 145, 230), Color.rgb(190, 110, 210),
            Color.rgb(80, 190, 205), Color.rgb(225, 230, 235),
        )
        val lightBright = intArrayOf(
            Color.rgb(98, 111, 128), Color.rgb(159, 36, 48), Color.rgb(27, 107, 59),
            Color.rgb(116, 80, 0), Color.rgb(36, 81, 122), Color.rgb(112, 65, 126),
            Color.rgb(21, 92, 105), Color.rgb(23, 33, 47),
        )
        val darkBright = intArrayOf(
            Color.rgb(176, 187, 200), Color.rgb(255, 105, 105), Color.rgb(120, 235, 155),
            Color.rgb(255, 220, 115), Color.rgb(125, 175, 255), Color.rgb(225, 145, 240),
            Color.rgb(115, 225, 240), Color.WHITE,
        )
    }

    private val ansiPattern = Regex("\\u001B\\[([0-9;]*)m")

    // Recognise the visible shell prefix only. Never infer privileges or change the payload.
    private val prompt = Regex("""^(?:[0-9]+\|)?(?:(?:[\w.-]*:|[\w.-]+@[\w.-]+[ :])[~/].*? )?[$#] """)

    internal fun shellLine(context: Context, value: String, fallback: Int = R.color.log_local_output): CharSequence {
        val lightMode = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_NO
        val plain = if ('\u001B' in value) ansiPattern.replace(value, "") else value
        val boundary = prompt.find(plain)?.value?.length ?: 0
        val result = SpannableStringBuilder()
        val output = context.getColor(fallback)
        val accent = context.getColor(R.color.accent)
        val command = context.getColor(R.color.text_primary)
        fun color(start: Int, end: Int, ink: Int) {
            if (start < end) result.setSpan(ForegroundColorSpan(ink), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val matches = ansiPattern.findAll(value)
        var cursor = 0
        var activeColor: Int? = null
        var bold = false

        fun appendSegment(end: Int) {
            if (end <= cursor) return
            val start = result.length
            result.append(value, cursor, end)
            val finish = result.length
            val explicit = activeColor
            when {
                explicit != null -> color(start, finish, explicit)
                boundary == 0 -> color(start, finish, output)
                else -> {
                    color(start, minOf(finish, boundary), accent)
                    color(maxOf(start, boundary), finish, command)
                }
            }
            if (bold) result.setSpan(
                StyleSpan(Typeface.BOLD), start, finish, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            cursor = end
        }

        val base = if (lightMode) AnsiPalette.light else AnsiPalette.dark
        val bright = if (lightMode) AnsiPalette.lightBright else AnsiPalette.darkBright
        fun ansiColor(code: Int): Int? = when (code) {
            in 30..37 -> base[code - 30]
            in 90..97 -> bright[code - 90]
            else -> null
        }

        fun indexed(index: Int): Int? = when (index) {
            in 0..7 -> base[index]
            in 8..15 -> bright[index - 8]
            in 16..231 -> {
                val n = index - 16
                fun level(i: Int) = if (i == 0) 0 else 55 + i * 40
                Color.rgb(level(n / 36), level(n / 6 % 6), level(n % 6))
            }
            in 232..255 -> (8 + 10 * (index - 232)).let { Color.rgb(it, it, it) }
            else -> null
        }
        matches.forEach { match ->
            appendSegment(match.range.first)
            val codes = match.groupValues[1].split(';').map { it.ifEmpty { "0" }.toIntOrNull() ?: -1 }
            var i = 0
            while (i < codes.size) {
                when (val code = codes[i++]) {
                    0 -> { activeColor = null; bold = false }
                    1 -> bold = true
                    22 -> bold = false
                    39 -> activeColor = null
                    38, 48, 58 -> {
                        // Consume background/underline operands too, so RGB zeros cannot reset foreground.
                        val color = when (codes.getOrNull(i++)) {
                            5 -> codes.getOrNull(i++)?.let { indexed(it) }
                            2 -> {
                                val r = codes.getOrNull(i++) ?: -1
                                val g = codes.getOrNull(i++) ?: -1
                                val b = codes.getOrNull(i++) ?: -1
                                if (r in 0..255 && g in 0..255 && b in 0..255) Color.rgb(r, g, b) else null
                            }
                            else -> null
                        }
                        if (code == 38 && color != null) activeColor = color
                    }
                    else -> ansiColor(code)?.let { activeColor = it }
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < value.length) appendSegment(value.length)
        return result
    }

    internal inner class LineViewHolder(
        private val textView: TextView,
    ) : RecyclerView.ViewHolder(textView) {
        private val density = textView.resources.displayMetrics.density
        private fun dp(value: Int) = (value * density + 0.5f).toInt()
        fun bind(item: Item, textSizeSp: Float) = with(textView) {
            val intro = item.text == welcomeText
            val command = item.tone == CompactLogRenderPolicy.Tone.COMMAND
            setPaddingRelative(0, 0, 0, dp(1))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setLineSpacing(0f, 1f)
            val ink = context.getColor(if (intro) R.color.text_secondary else item.tone.colorResource())
            setTextColor(ink)
            text = if (intro) {
                SpannableString(item.text).apply {
                    val firstEnd = item.text.indexOf('\n')
                    setSpan(StyleSpan(Typeface.BOLD), 0, firstEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(context.getColor(R.color.text_primary)), 0, firstEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val help = item.text.lastIndexOf('\n') + 1
                    setSpan(ForegroundColorSpan(context.getColor(R.color.log_command)), help,
                        help + TerminalWelcomeMessage.HELP_COMMAND.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else if (command) {
                val (prefix, body) = TerminalInput.displayCommand(item.text)
                SpannableStringBuilder(prefix + body).apply {
                    setSpan(ForegroundColorSpan(context.getColor(R.color.accent)), 0, prefix.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(context.getColor(R.color.text_primary)), prefix.length, length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                val value = item.text.removePrefix("> [Local] ")
                val fallback = when {
                    item.tone == CompactLogRenderPolicy.Tone.INFO || value.startsWith("/") &&
                        item.tone in setOf(CompactLogRenderPolicy.Tone.OPERATION, CompactLogRenderPolicy.Tone.TRANSPORT,
                            CompactLogRenderPolicy.Tone.FILE) -> R.color.log_local_output
                    else -> item.tone.colorResource()
                }
                shellLine(context, value, fallback)
            }
        }
    }
}

@ColorRes
private fun CompactLogRenderPolicy.Tone.colorResource(): Int = when (this) {
    CompactLogRenderPolicy.Tone.ERROR -> R.color.log_error
    CompactLogRenderPolicy.Tone.HINT -> R.color.log_hint
    CompactLogRenderPolicy.Tone.SUCCESS -> R.color.log_success
    CompactLogRenderPolicy.Tone.COMMAND -> R.color.log_command
    CompactLogRenderPolicy.Tone.WARNING -> R.color.log_warning
    CompactLogRenderPolicy.Tone.SYSTEM -> R.color.log_system
    CompactLogRenderPolicy.Tone.INFO -> R.color.log_info
    CompactLogRenderPolicy.Tone.LOCAL_OUTPUT -> R.color.log_local_output
    CompactLogRenderPolicy.Tone.TRANSPORT -> R.color.log_transport
    CompactLogRenderPolicy.Tone.FASTBOOT -> R.color.log_fastboot
    CompactLogRenderPolicy.Tone.FILE -> R.color.log_file
    CompactLogRenderPolicy.Tone.DATA -> R.color.log_data
    CompactLogRenderPolicy.Tone.OPERATION -> R.color.log_operation
    CompactLogRenderPolicy.Tone.INVENTORY -> R.color.log_inventory
}
