package cloud.rawkoon.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Images

/**
 * The Wholphin-style drawer: a column of icons always on screen, which opens with its labels when
 * focus enters it. The rail is always laid out at its open width; opening only scales its
 * background and fades the labels in, so it costs no layout. Closed, it only takes touches in its
 * visible strip, so taps on the page beside it land on the page.
 */
@SuppressLint("ViewConstructor")
class NavRail(
    context: Context,
    profileName: String,
    avatarUrl: () -> String?,
    images: Images,
    private val active: Destination,
    private val onSelect: (Destination) -> Unit,
) : FrameLayout(context) {
    private val scrim = FlatView(context).apply {
        setBackgroundColor(Tokens.rail)
        pivotX = 0f
    }
    private val items = LinkedHashMap<Destination, RailItem>()

    /** The entries in order, for Up and Down; built on first use, once all are added. */
    private val order by lazy { items.values.toList() }
    private val fades = mutableListOf<View>()
    private val closedScale = Tokens.RAIL_W.toFloat() / Tokens.RAIL_OPEN_W
    private val closedWidth = context.dp(Tokens.RAIL_W)
    private val touch = NavRailTouchState(closedWidth)
    var isOpen = false
        private set

    /** Where Right (and Back) sends focus from the rail. */
    var onExit: (() -> View?)? = null

    /** Told when the rail opens or closes, to dim the page behind. */
    var onOpenChanged: ((Boolean) -> Unit)? = null

    init {
        clipChildren = false
        addView(scrim, LayoutParams(context.dp(Tokens.RAIL_OPEN_W), LayoutParams.MATCH_PARENT))
        scrim.scaleX = closedScale

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(10), context.dp(18), 0, context.dp(18))
            clipChildren = false
        }
        column.addView(logoRow(), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(32)).apply { bottomMargin = context.dp(11) })
        for (destination in Destination.entries) {
            if (destination == Destination.SETTINGS) column.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
            val item = if (destination == Destination.PROFILE) {
                RailItem(context, destination, profileName, context.getString(R.string.switch_profile), avatarUrl, images, tall = true)
            } else {
                RailItem(context, destination, context.getString(destination.label), null, null, images, tall = false)
            }
            item.setActive(destination == active)
            item.setOnClickListener { onSelect(destination) }
            items[destination] = item
            fades += item.labels
            column.addView(item, LinearLayout.LayoutParams(context.dp(190), context.dp(if (item.tall) 46 else 36)).apply {
                bottomMargin = context.dp(if (destination == Destination.PROFILE) 13 else 3)
            })
        }
        addView(column, LayoutParams(context.dp(Tokens.RAIL_OPEN_W), LayoutParams.MATCH_PARENT))
        fades.forEach { it.alpha = 0f }

        whileAttachedOnFocusChange { now ->
            // Entering touch mode clears focus before the tap arrives: let that tap reach the open rail
            // even though the rail closes now, then forget it once the gesture ends.
            touch.onFocusChanged(focusCleared = now == null, inTouchMode = isInTouchMode, railOpen = isOpen)
            setOpen(now != null && isInside(now))
        }
    }

    /** Paper Noir brand: the raccoon and a flat Bricolage wordmark on the dark rail. */
    private fun logoRow() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val raccoon = ImageView(context).apply { setImageResource(R.drawable.logo_raccoon) }
        val size = context.dp(28)
        addView(raccoon, LinearLayout.LayoutParams(size, size).apply { marginStart = (context.dp(40) - size) / 2; marginEnd = (context.dp(40) - size) / 2 })
        val name = FlatLinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(label(context, 18f, Tokens.textPrimary, Fonts.title(context)).apply { text = context.getString(R.string.brand_name) })
            addView(label(context, 18f, Tokens.accent, Fonts.title(context)).apply {
                text = context.getString(R.string.brand_tv)
            }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(5) })
        }
        fades += name
        addView(name, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(12) })
    }

    /** The entry for the current page: where focus lands when it enters the rail. */
    fun activeItem(): View? = items[active]

    /** Gives the profile picture another try (or shows a new one), e.g. when the page comes back. */
    fun refreshAvatar() {
        items[Destination.PROFILE]?.loadAvatar()
    }

    private fun setOpen(open: Boolean) {
        if (open == isOpen) return
        isOpen = open
        scrim.animate().scaleX(if (open) 1f else closedScale).setDuration(Tokens.DRAWER_MS).setInterpolator(Tokens.ease).start()
        for (view in fades) {
            view.animate().alpha(if (open) 1f else 0f).setStartDelay(if (open) 60 else 0)
                .setDuration(if (open) 160 else 90).setInterpolator(Tokens.ease).start()
        }
        items.values.forEach { it.setOpen(open) }
        onOpenChanged?.invoke(open)
    }

    /**
     * The rail's entries keep their open width when closed, so a tap past the visible icons would
     * still hit an invisible row. Drop those touches while closed and let the page behind take them.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val kind = railTouchKind(event.actionMasked)
        if (!touch.receives(event.x, isOpen, kind)) return false
        val handled = super.dispatchTouchEvent(event)
        touch.afterDispatch(kind, handled)
        return handled
    }

    /** Wheel, scroll or hover input ends any touch-mode hand-off from the open rail. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        touch.onNonTouch()
        return super.dispatchGenericMotionEvent(event)
    }

    /** A touch landed on the page outside the rail: any touch-mode hand-off from the open rail is over. */
    fun onTouchOutside() {
        touch.onTouchOutside()
    }

    /** The gesture ended at the page root: any touch-mode hand-off from the open rail is over. */
    fun onGestureEnded() {
        touch.onGestureEnded()
    }

    /** Non-touch input reached the page root: any touch-mode hand-off from the open rail is over. */
    fun onNonTouch() {
        touch.onNonTouch()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) touch.onWindowFocusLost()
    }

    /**
     * Coming from the page, only Left enters the rail, and only on the current destination, as in
     * Wholphin. The rail is laid out at its open width even when closed, so without this its
     * entries would compete with the page's own views for up and down moves.
     */
    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (!hasFocus()) {
            val target = items[active]
            if (direction == FOCUS_LEFT && target != null) views.add(target)
            return
        }
        super.addFocusables(views, direction, focusableMode)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        if (direction == View.FOCUS_RIGHT) return onExit?.invoke() ?: focused
        // Up and down walk the entries in order: geometric search can't jump the gap above Settings
        if (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN) {
            val i = order.indexOf(focused)
            if (i >= 0) return order.getOrNull(if (direction == View.FOCUS_DOWN) i + 1 else i - 1) ?: focused
        }
        val next = super.focusSearch(focused, direction)
        if (next == null || !isInside(next)) return focused
        return next
    }

    private fun isInside(view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (parent === this) return true
            parent = parent.parent
        }
        return false
    }
}

/** True when a touch at [x] (local to the rail) belongs to it: all while open, only the visible strip while closed. */
internal fun railReceivesTouch(x: Float, isOpen: Boolean, closedWidth: Int): Boolean =
    isOpen || x < closedWidth

internal enum class RailTouchKind { DOWN, MOVE, UP, CANCEL, NON_TOUCH }

private fun railTouchKind(action: Int): RailTouchKind = when (action) {
    MotionEvent.ACTION_DOWN -> RailTouchKind.DOWN
    MotionEvent.ACTION_UP -> RailTouchKind.UP
    MotionEvent.ACTION_CANCEL -> RailTouchKind.CANCEL
    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> RailTouchKind.MOVE
    else -> RailTouchKind.NON_TOUCH
}

/**
 * The open rail's touch-mode hand-off: entering touch mode clears focus before the tap arrives, so
 * the gesture that did it must still reach the rail even though focus loss closes it. The hand-off
 * lasts one gesture and is dropped on any unhandled touch, gesture end, outside touch or non-touch event.
 */
internal class NavRailTouchState(private val closedWidth: Int) {
    private var handOff = false

    fun onFocusChanged(focusCleared: Boolean, inTouchMode: Boolean, railOpen: Boolean) {
        handOff = focusCleared && inTouchMode && railOpen
    }

    fun onTouchOutside() {
        handOff = false
    }

    fun onGestureEnded() {
        handOff = false
    }

    fun onNonTouch() {
        handOff = false
    }

    fun onWindowFocusLost() {
        handOff = false
    }

    fun receives(x: Float, isOpen: Boolean, kind: RailTouchKind): Boolean {
        if (kind == RailTouchKind.NON_TOUCH) handOff = false
        return railReceivesTouch(x, isOpen || handOff, closedWidth)
    }

    fun afterDispatch(kind: RailTouchKind, handled: Boolean) {
        if (kind == RailTouchKind.UP || kind == RailTouchKind.CANCEL || (kind == RailTouchKind.DOWN && !handled)) handOff = false
    }
}
