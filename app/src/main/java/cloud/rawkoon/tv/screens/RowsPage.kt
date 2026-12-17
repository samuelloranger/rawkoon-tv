package cloud.rawkoon.tv.screens

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.FindGroup
import cloud.rawkoon.tv.jellyfin.HomeRow
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.isSessionEnded
import cloud.rawkoon.tv.ui.Card
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.FocusParking
import cloud.rawkoon.tv.ui.Header
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.MessagePanel
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.RowItem
import cloud.rawkoon.tv.ui.Rows
import cloud.rawkoon.tv.ui.Section
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.arrive
import cloud.rawkoon.tv.ui.backdropRequest
import cloud.rawkoon.tv.ui.cardCaption
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.isWithin
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.CancellationException

/**
 * A rail page made of titled rows under a header, like home: home itself, search results and
 * favorites. The header and the backdrop follow focus once it rests; [show] swaps the rows without
 * ever moving focus off the card it is on. Subclasses decide where the rows come from.
 */
abstract class RowsPage(
    activity: MainActivity,
    session: JellyfinSession,
    active: Destination,
    headerTop: Int,
    rowsTop: Int,
    /** The id of the view above the first row, when the page has one: Up from the first row goes to it. */
    private val aboveId: Int = View.NO_ID,
    /** Room reserved above the rows for the queue bar ([showQueueActions]); the page shifts its rows down by it. */
    private val queueBarHeight: Int = 0,
) : RailScreen(activity, session, active) {
    private val header = Header(context, app.images)
    protected val rows = Rows(context)
    private val message = MessagePanel(context)
    private val parking = FocusParking(context)
    private var backdropUrl: String? = null

    /** Set by a long absence: the next rows shown start at the first card of the first row instead of carrying on. */
    private var startOver = false

    /**
     * "Play all" / "Shuffle" over the rows, for a page whose rows are one list (favorites):
     * Down from it lands on the first row, Left past its first button on the rail, and Up from
     * the first row returns to it while it's shown.
     */
    private val queueBar = object : LinearLayout(context) {
        override fun focusSearch(focused: View?, direction: Int): View? {
            val next = super.focusSearch(focused, direction)
            return when {
                direction == View.FOCUS_DOWN -> firstFocus() ?: focused
                next != null && next.isWithin(this) -> next
                direction == View.FOCUS_LEFT -> rail.activeItem() ?: focused
                else -> focused
            }
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }.noClip()
    private val playAllButton = PillButton(context, context.getString(R.string.play_all), Icon.EPISODES).apply {
        id = View.generateViewId()
        visibility = View.GONE
    }
    private val shuffleButton = PillButton(context, context.getString(R.string.shuffle), Icon.SHUFFLE).apply { visibility = View.GONE }
    private var onQueuePlayAll: () -> Unit = {}
    private var onQueueShuffle: () -> Unit = {}

    /** The focused card, whose neighbours are prefetched once focus rests. */
    private var prefetchFrom: Card? = null
    private val settleBackdrop = Runnable {
        backdrop.show(backdropUrl)
        prefetchFrom?.let(::prefetchAround)
        prefetchFrom = null
    }

    init {
        content.addView(header, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(Tokens.CONTENT_START)
            topMargin = context.dp(headerTop)
        })
        if (queueBarHeight > 0) {
            queueBar.addView(playAllButton)
            queueBar.addView(shuffleButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(4) })
            playAllButton.setOnClickListener { onQueuePlayAll() }
            shuffleButton.setOnClickListener { onQueueShuffle() }
            content.addView(queueBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(queueBarHeight)).apply {
                leftMargin = context.dp(Tokens.CONTENT_START - Tokens.RING_INSET)
                topMargin = context.dp(rowsTop - queueBarHeight)
            })
        }
        content.addView(rows, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = context.dp(rowsTop)
        })
        content.addView(message, MessagePanel.params())
        content.addView(parking, FrameLayout.LayoutParams(1, 1))
        // The rows are clipped to their area, so rows gliding up never pass over the header
        content.clipChildren = true
        header.visibility = View.INVISIBLE
    }

    /** Hides the queue bar again (the rows it queues are gone). */
    protected fun hideQueueActions() {
        if (playAllButton.hasFocus() || shuffleButton.hasFocus()) rail.activeItem()?.requestFocus()
        playAllButton.visibility = View.GONE
        shuffleButton.visibility = View.GONE
        queueBar.visibility = View.GONE
        rows.sections().firstOrNull()?.row?.cards()?.forEach { it.nextFocusUpId = aboveId }
    }

    /** Shows the "Play all" / "Shuffle" bar over the rows (the page reserved [queueBarHeight] for it). */
    protected fun showQueueActions(onPlayAll: () -> Unit, onShuffle: () -> Unit) {
        onQueuePlayAll = onPlayAll
        onQueueShuffle = onShuffle
        playAllButton.visibility = View.VISIBLE
        shuffleButton.visibility = View.VISIBLE
        queueBar.visibility = View.VISIBLE
        rows.sections().firstOrNull()?.row?.cards()?.forEach { it.nextFocusUpId = playAllButton.id }
    }

    /** True when the first item is previewed if rows arrive while focus is off the cards (on the rail, say). */
    protected open val previewsFirstItem: Boolean get() = true

    protected fun hasRows() = rows.column.childCount > 0

    /** Where a Down from above lands: the first row's card, or the message's button when there is no row. */
    protected fun firstFocus(): View? =
        rows.sections().firstOrNull()?.row?.remembered() ?: message.button?.takeIf { it.isShown }

    /**
     * Shows [list], keeping every row whose cards haven't changed. Focus comes back to the same
     * card in the same row within the same main-thread pass, so no frame ever shows it elsewhere.
     */
    protected fun show(list: List<HomeRow>) {
        hideMessage()
        header.visibility = View.VISIBLE
        val current = rows.sections()
        val fresh = startOver
        startOver = false
        if (current.map { it.id to it.signature } == list.map { it.id to it.signature }) return
        val hadFocus = rows.hasFocus()
        // Rows landing on an empty page arrive; rows refreshed in place stay still
        val arriving = current.isEmpty() && isFullyShown
        val focusedRow = rows.focusedSection()?.id
        val focusedKey = (view.findFocus() as? RowItem)?.key
        val keep = current.associateBy { it.id }
        val next = list.map { row -> keep[row.id]?.takeIf { it.signature == row.signature } ?: section(row) }
        // A rebuilt row would start at its first card: it carries on from where the old one was, and
        // shows what changed on its cards too, when the page is there to see it
        val showChanges = isFullyShown
        if (!fresh) next.forEach { section -> keep[section.id]?.takeIf { it !== section }?.let { section.row.takeOver(it.row, showChanges) } }
        val restore = {
            if (fresh) {
                focusDefault()
            } else {
                val section = next.firstOrNull { it.id == focusedRow } ?: next.first()
                focusedKey?.let { section.row.remember(it) }
                section.row.restoreFocus()
            }
        }
        parking.around(hadFocus, rebuild = {
            replaceRows(next)
            if (fresh) rows.reset()
            rows.remember(next.firstOrNull { !fresh && it.id == focusedRow } ?: next.first())
        }, restore = { restore() })
        if (!hadFocus && view.findFocus() == null) restore()
        if (arriving) next.arrive()
        rewireUp(current.firstOrNull(), next.first())
        if (previewsFirstItem && !hadFocus && view.findFocus() !is Card) list.first().items.firstOrNull()?.let(::preview)
        rows.post { rows.focusedSection()?.let(rows::reveal) }
    }

    /**
     * Back after a long time away: like the big TV apps, the page starts over at the top, every row
     * at its first card, and the next refresh of the rows does too instead of carrying on.
     */
    override fun onLongAbsence() {
        startOver = true
        rows.sections().forEach { it.row.startOver() }
        rows.reset()
        if (hasRows()) focusDefault()
    }

    /** Called when the rows are about to be replaced or removed: a page that looks things up for the focused card drops them here. */
    protected open fun onRowsReplaced() {}

    private fun replaceRows(sections: List<Section>) {
        onRowsReplaced()
        rows.column.removeAllViews()
        sections.forEach { rows.column.addView(it) }
    }

    /** The first row may have changed or moved: Up from its cards leads to what is above, and from no other. */
    private fun rewireUp(oldFirst: Section?, newFirst: Section) {
        oldFirst?.row?.cards()?.forEach { it.nextFocusUpId = View.NO_ID }
        val up = if (queueBar.visibility == View.VISIBLE) playAllButton.id else aboveId
        newFirst.row.cards().forEach { it.nextFocusUpId = up }
    }

    /**
     * Removes every row, and the header and backdrop with them. Focus held in the rows goes to the
     * rail. Does nothing when nothing is shown.
     */
    protected fun clear() {
        cancelClip()
        if (!hasRows() && backdropUrl == null) return
        hideQueueActions()
        header.visibility = View.INVISIBLE
        backdropUrl = null
        mainHandler.removeCallbacks(settleBackdrop)
        mainHandler.post(settleBackdrop)
        if (!hasRows()) return
        onRowsReplaced()
        parking.around(rows.hasFocus(), rebuild = {
            rows.column.removeAllViews()
            rows.reset()
        }, restore = { rail.activeItem()?.requestFocus() })
    }

    /** Replaces everything with [text]; when that leaves nothing focused, the rail takes focus. */
    protected fun showEmpty(text: String) {
        hideMessage()
        clear()
        showMessage(text)
        if (view.findFocus() == null) rail.activeItem()?.requestFocus()
    }

    protected fun hideMessage() = message.hide()

    /**
     * A centered message; with an [action] (the button's label and what it does) it carries a
     * button, which takes focus only if [takeFocus].
     */
    protected fun showMessage(text: String, action: Pair<String, () -> Unit>? = null, takeFocus: Boolean = false) =
        message.show(text, action, takeFocus, aboveId)

    /**
     * Reports a failed load: an ended session says so (retrying can't help), anything else offers
     * [retry]. With [silentIfRows] a failed refresh of rows already on screen stays silent;
     * otherwise the rows give way to the error, so stale results are never passed off as current.
     */
    protected fun fail(e: Exception, errorText: Int, retry: () -> Unit, takeFocus: Boolean, silentIfRows: Boolean = false) {
        if (e is CancellationException) throw e
        val expired = e.isSessionEnded()
        if (!expired && silentIfRows && hasRows()) return
        clear()
        showMessage(string(if (expired) R.string.error_session else errorText), if (expired) null else messageAction(retry), takeFocus)
    }

    /** One row per group in [found], in its order. */
    protected fun rowsFor(found: Map<FindGroup, List<MediaItem>>) =
        found.map { (group, items) -> HomeRow(group.name, groupTitle(group), items, group.landscape) }

    private fun groupTitle(group: FindGroup) = string(
        when (group) {
            FindGroup.MOVIES -> R.string.find_row_movies
            FindGroup.SERIES -> R.string.find_row_shows
            FindGroup.EPISODES -> R.string.find_row_episodes
            FindGroup.COLLECTIONS -> R.string.find_row_collections
        },
    )

    /** The card for [item] in the row [rowId]; a page whose cards look or open differently overrides it. */
    protected open fun card(item: MediaItem, landscape: Boolean, rowId: String) =
        Card(context, item, landscape, app.images, ::onFocused, { openItem(it.item) }, cardCaption(item)).withMenu()

    /** The cards of [row]; a page with rows of something other than titles builds those itself. */
    protected open fun cards(row: HomeRow): List<View> = row.items.map { card(it, row.landscape, row.id) }

    private fun section(row: HomeRow) = Section(context, row.id, row.title).apply {
        signature = row.signature
        this.row.setCards(cards(row))
        this.row.onLeftEdge = { rail.activeItem() }
    }

    protected fun preview(item: MediaItem) {
        header.show(item)
        previewClip(item)
        backdropUrl = backdropRequest(item.backdropUrl)
        mainHandler.removeCallbacks(settleBackdrop)
        mainHandler.postDelayed(settleBackdrop, Tokens.BACKDROP_SETTLE_MS)
    }

    protected open fun onFocused(card: Card) {
        preview(card.item)
        prefetchFrom = card
    }

    /**
     * Swaps the focused card's backdrop for [url], for a card that carries none and looked one up.
     * With [now] it is shown at once; otherwise it waits for the settle already pending.
     */
    protected fun useBackdrop(url: String?, now: Boolean) {
        backdropUrl = backdropRequest(url)
        if (!now) return
        mainHandler.removeCallbacks(settleBackdrop)
        mainHandler.post(settleBackdrop)
    }

    /** Fetches, behind visible loads, the logos and backdrops of the cards next to [card], so they are ready when focus gets there. */
    private fun prefetchAround(card: Card) {
        val strip = card.parent as? ViewGroup ?: return
        val index = strip.indexOfChild(card)
        for (i in (index - 1)..(index + 2)) {
            val near = (strip.getChildAt(i) as? Card)?.item ?: continue
            if (near === card.item) continue
            header.prefetch(near)
            backdropRequest(near.backdropUrl)?.let(app.images::warm)
        }
    }

    override fun contentFocus(): View? = super.contentFocus() ?: rows.focusedSection()?.row?.remembered() ?: firstFocus()

}
