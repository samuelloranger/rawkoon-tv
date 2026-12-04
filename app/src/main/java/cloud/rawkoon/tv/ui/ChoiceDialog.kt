package cloud.rawkoon.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/** A grid panel's width: two 255 dp tiles plus the panel's own padding and the gap between them. */
private const val MENU_W = 550

/**
 * A panel over the page, which dims behind it, holding either a list of values
 * ([ChoiceDialog]) or a grid of actions ([MenuDialog]). The panel carries the title, an optional
 * subtitle, a hairline, then the choices as rows: an icon, a label, and a trailing mark for the
 * current one. Focus fills a row instead of ringing a floating pill, so a long menu reads as one
 * menu rather than a stack of buttons. Arrow keys stay inside it; Back and Menu close it, and the
 * screen owning it calls [close] on Back.
 */
@SuppressLint("ViewConstructor")
abstract class PanelDialog(
    context: Context,
    title: String,
    subtitle: String? = null,
    /** Fixed width in dp for a grid; null wraps the content up to [MAX_W]. */
    private val fixedWidth: Int? = null,
) : FrameLayout(context) {
    /** The height of a row, and the gap between two of them. */
    protected val rowHeight = context.dp(ROW_H)
    protected val gap = context.dp(GAP)

    protected val panel: LinearLayout = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val limit = fixedWidth?.let { context.dp(it) } ?: context.dp(MAX_W)
            if (fixedWidth != null || measuredWidth > limit) {
                super.onMeasure(MeasureSpec.makeMeasureSpec(limit, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Tokens.surface, context.dpf(RADIUS)).apply { setStroke(1, EDGE) }
        elevation = context.dpf(16f)
        minimumWidth = context.dp(MIN_W)
        setPadding(context.dp(PAD_H), context.dp(PAD_TOP), context.dp(PAD_H), context.dp(PAD_BOTTOM))
    }

    private val items = mutableListOf<View>()
    private var footer: View? = null
    private var columns = 1
    private var returnFocus: View? = null
    private var closing = false
    private var initialFocus = 0

    /**
     * Runs once, when the panel starts closing, whatever closed it: a choice, Back, or the Menu
     * key, which the panel handles itself. That last path is why the owner cannot rely on its own
     * close() being the only one.
     */
    var onClosed: () -> Unit = {}

    init {
        isClickable = true
        setBackgroundColor(SCRIM)
        panel.addView(label(context, 20f, Tokens.textPrimary, Fonts.title(context)).apply {
            text = title
            maxLines = 2
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!subtitle.isNullOrBlank()) {
            panel.addView(label(context, 12.5f, Tokens.textMuted, Fonts.medium(context)).apply { text = subtitle },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(3) })
        }
        addView(panel, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    /** Adds the hairline, lets [content] fill the body, then attaches it; [maxHeight] scrolls a long list. */
    protected fun body(maxHeight: Int? = null, content: (LinearLayout) -> Unit) {
        panel.addView(FlatView(context).apply { setBackgroundColor(EDGE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = context.dp(14)
            bottomMargin = context.dp(8)
        })
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        content(column)
        val host: View = if (maxHeight == null) {
            column
        } else {
            // The scroll view clips its own children, so a row below the cap never paints over
            // the panel's padding or a scrolled-away row over the title
            CappedScrollView(context, context.dp(maxHeight)).apply {
                isFocusable = false
                isVerticalScrollBarEnabled = false
                addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        panel.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** The focusable choices in reading order, how many fit a row, and the separated last action. */
    protected fun tiles(items: List<View>, columns: Int = 1, footer: View? = null, focus: Int = 0) {
        this.items.clear()
        this.items += items
        this.columns = columns.coerceAtLeast(1)
        this.footer = footer
        this.initialFocus = focus.coerceIn(0, (items.size + if (footer != null) 1 else 0) - 1)
    }

    /** A row in the list: its glyph, label and trailing mark, filled light while focused. */
    protected fun row(glyph: String?, text: String, trailing: String? = null, run: () -> Unit): View =
        MenuRow(context, glyph, text, trailing).apply {
            setOnClickListener {
                close()
                run()
            }
        }

    /** One tile of a grid, laid out two to a row. */
    protected fun grid(rows: List<View>, footerRow: View? = null) {
        body { column ->
            rows.chunked(2).forEachIndexed { i, chunk ->
                val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                chunk.forEachIndexed { j, tile ->
                    line.addView(tile, LinearLayout.LayoutParams(0, rowHeight, 1f).apply {
                        if (j > 0) marginStart = gap
                    })
                }
                // A last row with one tile keeps its width, so the grid stays a grid
                if (chunk.size == 1) line.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = gap })
                column.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = gap
                })
            }
            if (footerRow != null) {
                column.addView(FlatView(context).apply { setBackgroundColor(EDGE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    topMargin = context.dp(14)
                    bottomMargin = context.dp(8)
                })
                column.addView(footerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight))
            }
        }
        tiles(rows, columns = 2, footer = footerRow)
    }

    fun open(parent: ViewGroup) {
        returnFocus = parent.findFocus()
        parent.addView(this, fill())
        alpha = 0f
        panel.scaleX = OPEN_SCALE
        panel.scaleY = OPEN_SCALE
        animate().alpha(1f).setDuration(Tokens.SCREEN_FADE_MS).setInterpolator(Tokens.settle).start()
        panel.animate().scaleX(1f).scaleY(1f).setDuration(OPEN_MS).setInterpolator(Tokens.ease).start()
        // The panel is measured by then, and focus inside it never reaches the page below
        post {
            val first = items.getOrNull(initialFocus.coerceAtMost(items.size - 1)) ?: items.firstOrNull() ?: footer
            first?.requestFocus()
        }
    }

    fun close() {
        if (closing) return
        closing = true
        // Before the view leaves, so the screen owning it forgets it now: a Menu key closes the
        // panel from inside, and the screen's own close() never runs on that path
        onClosed()
        // Focus goes back before the panel leaves, so Android doesn't hand it to the page's first row meanwhile
        returnFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        panel.animate().scaleX(OPEN_SCALE).scaleY(OPEN_SCALE).setDuration(CLOSE_MS).setInterpolator(Tokens.settle).start()
        animate().alpha(0f).setDuration(CLOSE_MS).setInterpolator(Tokens.settle).withEndAction {
            (parent as? ViewGroup)?.removeView(this)
        }.start()
    }

    /** Keeps every arrow inside the panel: the grid's own arithmetic, then the separated last action. */
    override fun focusSearch(focused: View?, direction: Int): View? {
        val count = items.size
        if (count == 0) return focused
        val index = items.indexOf(focused)
        if (index < 0) {
            val last = footer ?: return focused
            if (focused !== last) return focused
            val start = (count - 1) / columns * columns
            return when (direction) {
                FOCUS_UP -> nearestInRow(last, start) ?: items.last()
                else -> focused
            }
        }
        val move = when (direction) {
            FOCUS_UP -> Move.UP
            FOCUS_DOWN -> Move.DOWN
            FOCUS_LEFT -> Move.LEFT
            FOCUS_RIGHT -> Move.RIGHT
            else -> return focused
        }
        val next = nextIndex(index, count, columns, move)
        if (next != index) return items[next]
        if (direction == FOCUS_DOWN && footer != null) return footer
        return focused
    }

    /** The tile of [row], starting at [start], whose middle is nearest the focused view's. */
    private fun nearestInRow(from: View, start: Int): View? {
        val last = items.size - 1
        if (start > last) return null
        val x = from.left + from.width / 2f
        return (start..last).minByOrNull { i ->
            val tile = items[i]
            kotlin.math.abs(tile.left + tile.width / 2f - x)
        }?.let(items::get)
    }

    /** Menu again closes it, as Back does. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) close()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** A scroll view that takes the room its content needs, up to [maxHeight]. */
    protected class CappedScrollView(context: Context, private val maxHeight: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }

    private companion object {
        const val MIN_W = 340
        const val MAX_W = 620
        const val PAD_H = 20
        const val PAD_TOP = 18
        const val PAD_BOTTOM = 16
        const val ROW_H = 46
        const val GAP = 6
        const val RADIUS = 18f
        const val OPEN_MS = 180L
        const val CLOSE_MS = 100L
        const val OPEN_SCALE = 0.97f
        const val SCRIM = 0xC4000000.toInt()
        const val EDGE = 0x24FFFFFF
    }
}

/** The choices of a setting, a track or a sort: one column of rows, the current one checked. */
@SuppressLint("ViewConstructor")
class ChoiceDialog(
    context: Context,
    title: String,
    choices: List<Pair<String, () -> Unit>>,
    selected: Int = 0,
    subtitle: String? = null,
) : PanelDialog(context, title, subtitle) {
    init {
        val rows = choices.mapIndexed { i, (text, run) -> row(null, text, if (i == selected) Icon.CHECK else null, run) }
        body(maxHeight = 360) { column ->
            rows.forEachIndexed { i, choice ->
                column.addView(choice, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight).apply {
                    if (i > 0) topMargin = gap
                })
            }
        }
        tiles(rows, columns = 1, focus = selected)
    }
}

/**
 * A menu of actions, two to a row, with its destructive last action under a hairline
 * ("Sign out"): what a card's card menu shows as a popover, as a panel over the page.
 */
@SuppressLint("ViewConstructor")
class MenuDialog(
    context: Context,
    title: String,
    entries: List<Entry>,
    subtitle: String? = null,
    danger: Entry? = null,
) : PanelDialog(context, title, subtitle, fixedWidth = MENU_W) {
    /** One action: its Font Awesome glyph, its label, and what it does once the panel has closed. */
    class Entry(val glyph: String, val text: String, val run: () -> Unit)

    init {
        val rows = entries.map { entry -> row(entry.glyph, entry.text, run = entry.run) }
        val last = danger?.let { entry -> row(entry.glyph, entry.text, run = entry.run) }
        grid(rows, last)
    }
}

/** One focusable line of a panel: glyph, label, optional trailing mark; filled light while focused. */
@SuppressLint("ViewConstructor")
internal class MenuRow(context: Context, glyph: String?, text: String, trailing: String?) : FrameLayout(context) {
    private val fill = FlatView(context).apply {
        background = rounded(Tokens.textPrimary, context.dpf(10f))
        alpha = 0f
    }
    private val glyphView: android.widget.TextView? = glyph?.let { icon(context, it, 15f, Tokens.textMuted) }
    private val mark: android.widget.TextView? = trailing?.let { icon(context, it, 15f, Tokens.accent) }
    private val labelView = label(context, 14.5f, Tokens.textSoft, Fonts.medium(context)).apply { this.text = text }

    init {
        isFocusable = true
        isClickable = true
        setBackground(rounded(Tokens.surfaceHigh, context.dpf(10f)))
        contentDescription = text
        addView(fill, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), 0, context.dp(14), 0)
        }
        glyphView?.let { line.addView(it, LinearLayout.LayoutParams(context.dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(10) }) }
        line.addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mark?.let { line.addView(it, LinearLayout.LayoutParams(context.dp(22), ViewGroup.LayoutParams.WRAP_CONTENT)) }
        addView(line, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setOnFocusChangeListener { _, focused ->
            fill.animate().alpha(if (focused) 1f else 0f)
                .setDuration(if (focused) Tokens.FOCUS_IN_MS else Tokens.FOCUS_OUT_MS)
                .setInterpolator(Tokens.settle).start()
            labelView.setTextColor(if (focused) Tokens.background else Tokens.textSoft)
            glyphView?.setTextColor(if (focused) Tokens.background else Tokens.textMuted)
            mark?.setTextColor(if (focused) Tokens.background else Tokens.accent)
        }
    }
}

/** A key moving through a grid of [columns]; a move that would leave it keeps the index. */
internal enum class Move { UP, DOWN, LEFT, RIGHT }

/**
 * The index [move] leads to from [from] in a grid of [count] tiles [columns] wide. Down from a
 * full row whose neighbour below is missing lands on the last row's only tile instead of sticking.
 */
internal fun nextIndex(from: Int, count: Int, columns: Int, move: Move): Int {
    if (count <= 0) return 0
    val cols = columns.coerceAtLeast(1)
    val index = from.coerceIn(0, count - 1)
    return when (move) {
        Move.LEFT -> if (index % cols > 0) index - 1 else index
        Move.RIGHT -> if (index % cols < cols - 1 && index + 1 < count) index + 1 else index
        Move.UP -> if (index - cols >= 0) index - cols else index
        Move.DOWN -> {
            val lastRowStart = (count - 1) / cols * cols
            when {
                index + cols < count -> index + cols
                index < lastRowStart -> count - 1
                else -> index
            }
        }
    }
}
