package cloud.rawkoon.tv.screens

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.jellyfin.BrowseFilters
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.LibraryFilter
import cloud.rawkoon.tv.jellyfin.LibraryQuery
import cloud.rawkoon.tv.jellyfin.LibrarySort
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.PagedItems
import cloud.rawkoon.tv.jellyfin.browseFilters
import cloud.rawkoon.tv.jellyfin.browseKey
import cloud.rawkoon.tv.jellyfin.isSessionEnded
import cloud.rawkoon.tv.jellyfin.savedBrowse
import cloud.rawkoon.tv.jellyfin.savedSort
import cloud.rawkoon.tv.jellyfin.sortKey
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.playback.buildPlayQueue
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.ui.riseIn
import cloud.rawkoon.tv.ui.ChoiceDialog
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.Header
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.LetterColumn
import cloud.rawkoon.tv.ui.MessagePanel
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.PosterCell
import cloud.rawkoon.tv.ui.PosterGrid
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.backdropRequest
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.isWithin
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind

/**
 * The Movies, Shows or Collections grid ([kind]), or, given a [parentId], the titles of one
 * collection. The grid pages the server 100 titles at a time and recycles its posters, so a
 * library of thousands scrolls as smoothly as a short one; the A to Z column jumps by asking the
 * server how many titles come before a letter. The backdrop follows the focused poster once
 * focus rests.
 */
class LibraryScreen(
    activity: MainActivity,
    session: JellyfinSession,
    val kind: Destination,
    private val parentId: String? = null,
    private val collectionTitle: String? = null,
) : RailScreen(activity, session, kind) {
    private val paged = PagedItems()
    private val grid = PosterGrid(context, app.images, paged)
    private val letters = LetterColumn(context, ::jumpToLetter)
    private val count = label(context, 12f, Tokens.textMuted, Fonts.medium(context))
    private val sortButton = PillButton(context, "")
    private val filterButton = PillButton(context, "")

    /** "Play all" / "Shuffle" for the grid as filtered and sorted; shown once titles are in (never on the collections index). */
    private val playAllButton = PillButton(context, string(R.string.play_all), Icon.EPISODES).apply { visibility = View.GONE }
    private val shuffleButton = PillButton(context, string(R.string.shuffle), Icon.SHUFFLE).apply { visibility = View.GONE }
    private var queueBusy = false
    private val message = MessagePanel(context)
    private val header = Header(context, app.images, compact = true)
    private val bar = object : LinearLayout(context) {
        /** Down returns to the grid, Left past the first button to the rail; nothing else leaves the bar. */
        override fun focusSearch(focused: View?, direction: Int): View? {
            val next = super.focusSearch(focused, direction)
            return when {
                direction == View.FOCUS_DOWN -> grid.focusTarget() ?: focused
                next != null && next.isWithin(this) -> next
                direction == View.FOCUS_LEFT -> rail.activeItem() ?: focused
                else -> focused
            }
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }.noClip()
    private var dialog: ChoiceDialog? = null

    /** The genres, studios and years the filter offers, read once and kept for this visit. */
    private var browseLists: BrowseFilters? = null
    private var browseJob: Job? = null
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var focusWhenLoaded = false
    private var backdropUrl: String? = null
    private val settleBackdrop = Runnable { backdrop.show(backdropUrl) }

    /** What this page lists: collections, or movies and shows inside one. */
    private val types = when {
        kind == Destination.MOVIES -> listOf(BaseItemKind.MOVIE)
        kind == Destination.SHOWS -> listOf(BaseItemKind.SERIES)
        parentId == null -> listOf(BaseItemKind.BOX_SET)
        else -> listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES)
    }

    private val host = object : LibraryLoader.Host {
        override fun restarted(jumping: Boolean) {
            if (message.hasFocus()) focusWhenLoaded = true
            // A restarted grid is no longer at a letter
            if (!jumping) letters.active = null
            // A new list (sort, filter, retry): its first focus fills the header again
            if (!jumping) header.clear()
            message.hide()
            grid.reset()
            count.text = ""
        }

        override fun firstPageLoaded(total: Int, jumpIndex: Int?) {
            grid.pageLoaded(0, firstLoad = true, arriving = isFullyShown && total > 0)
            count.text = context.resources.getQuantityString(R.plurals.library_count, total, total)
            // The collections index itself holds no playable titles; every other grid queues whole
            val queueable = total > 0 && (parentId != null || kind != Destination.COLLECTIONS)
            if (!queueable && (playAllButton.hasFocus() || shuffleButton.hasFocus())) sortButton.requestFocus()
            playAllButton.visibility = if (queueable) View.VISIBLE else View.GONE
            shuffleButton.visibility = if (queueable) View.VISIBLE else View.GONE
            if (isFullyShown) count.riseIn(rise = 4f, duration = Tokens.HEADER_IN_MS)
            if (total == 0) {
                val filtered = loader.query.filter != LibraryFilter.ALL || loader.query.hasBrowse
                showMessage(string(if (filtered) R.string.library_empty_filtered else R.string.library_empty), retry = true)
                return
            }
            if (jumpIndex != null) grid.jumpTo(jumpIndex.coerceAtMost(total - 1))
            if (focusWhenLoaded) focusGridWhenLaidOut()
        }

        override fun pageFetched(page: Int) {
            grid.pageLoaded(page, firstLoad = false)
            if (grid.hasFocus()) showBackdropOf(grid.lastPosition)
        }

        override fun pageRefreshed(page: Int) = grid.pageLoaded(page, firstLoad = false)

        override fun loadFailed(e: Exception) {
            val expired = e.isSessionEnded()
            showMessage(string(if (expired) R.string.error_session else R.string.library_error), retry = !expired)
        }

        override fun jumpTo(index: Int) = grid.jumpTo(index)
    }

    /** Where this page's sort is remembered: one key per library, and one per collection. */
    private val sortPage = parentId?.let { "collection:$it" } ?: kind.name

    /** Sorts are shared by every TV and profile on a server; this one's local copy is keyed by its Jellyfin address. */
    private val sortServer = session.profile.jellyfinUrl

    /** Set once someone sorts, filters or jumps to a letter here: the page is theirs, and the shared sort no longer applies. */
    private var touched = false

    private val loader: LibraryLoader = LibraryLoader(scope, session, paged, types, parentId, host).also { loader ->
        savedSort(Prefs.librarySort(context, sortServer, sortPage))?.let { loader.query = it }
        savedBrowse(Prefs.libraryFilter(context, sortServer, sortPage))?.let { saved ->
            loader.query = loader.query.copy(genre = saved.genre, studio = saved.studio, year = saved.year)
        }
    }

    init {
        backdrop.strength = 0.5f
        backdrop.frameFraction = Tokens.FRAME_W_GRID
        bar.addView(label(context, 32f, Tokens.textPrimary, Fonts.title(context)).apply {
            text = collectionTitle ?: string(kind.label)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(TITLE_GAP) })
        bar.addView(sortButton)
        bar.addView(filterButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(BUTTON_GAP) })
        bar.addView(playAllButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(BUTTON_GAP) })
        bar.addView(shuffleButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(BUTTON_GAP) })
        bar.addView(count, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(COUNT_GAP) })
        content.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(Tokens.CONTENT_START - Tokens.RING_INSET - BAR_BLEED)
            topMargin = context.dp(BAR_TOP)
        })

        content.addView(header, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(Tokens.CONTENT_START)
            topMargin = context.dp(HEADER_TOP)
        })

        // The grid is clipped to its own box, so rows gliding up never pass over the bar
        val gridBox = FrameLayout(context)
        gridBox.addView(grid, FrameLayout.LayoutParams(context.dp(Tokens.CONTENT_START - Tokens.RING_INSET + PosterGrid.SPAN * PosterCell.CELL_W), ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(gridBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = context.dp(GRID_TOP) })
        content.addView(letters, FrameLayout.LayoutParams(context.dp(LETTERS_W), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
            topMargin = context.dp(LETTERS_TOP)
            bottomMargin = context.dp(LETTERS_BOTTOM)
            marginEnd = context.dp(LETTERS_END)
        })
        content.addView(message, MessagePanel.params())

        grid.onFocused = ::showBackdropOf
        grid.onOpen = ::open
        grid.onCell = { cell -> cardMenus.attach(cell, { cell.item }) { id, change -> grid.change(id, change) } }
        grid.onPages = loader::fetch
        grid.onLeftEdge = { rail.activeItem() }
        grid.onTopEdge = { sortButton }
        grid.onRightEdge = { letters }
        letters.onLeft = { grid.focusTarget() }
        sortButton.setOnClickListener { showSortChoices() }
        filterButton.setOnClickListener { showFilterChoices() }
        playAllButton.setOnClickListener { playGridQueue(shuffled = false) }
        shuffleButton.setOnClickListener { playGridQueue(shuffled = true) }
        paintButtons()
        // The shared sort decides the first load, so the page loads once; a slow Rawkoon gets a moment, then the local copy stands
        scope.launch {
            withTimeoutOrNull(SHARED_SORT_WAIT_MS) { followSharedSort() }
            if (touched) return@launch
            paintButtons()
            loader.reload()
        }
    }

    private fun rawkoon() = (app.profiles.get(session.profile.id) ?: session.profile).rawkoonDiscover(context)

    /**
     * Reads the sorts the server keeps for every TV, refreshes the local copy, and takes this page's
     * if another TV changed it since. No Rawkoon, or one too old to keep sorts: the local copy stands.
     */
    private suspend fun followSharedSort() {
        val api = rawkoon() ?: return
        val shared = try {
            api.librarySorts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        shared.forEach { (page, value) -> Prefs.setLibrarySort(context, sortServer, page, value) }
        val wanted = savedSort(shared[sortPage]) ?: return
        if (!touched) loader.query = loader.query.copy(sort = wanted.sort, reverse = wanted.reverse)
    }

    private fun paintButtons() {
        sortButton.label.text = string(R.string.library_sort_button, string(sortLabel(loader.query.sort)))
        filterButton.label.text = filterButtonText()
    }

    /** "Filter: All", or "Filter: All · Drama · 2020" once a genre, studio or year narrows the grid. */
    private fun filterButtonText(): String {
        val base = string(filterLabel(loader.query.filter))
        val browse = listOfNotNull(loader.query.genre, loader.query.studio?.name, loader.query.year?.toString())
            .joinToString(" · ")
            .take(BROWSE_LABEL_MAX)
        return if (browse.isEmpty()) string(R.string.library_filter_button, base)
        else string(R.string.library_filter_button_browse, base, browse)
    }

    private fun showSortChoices() = present(sortDialog(context, loader.query, ::apply))

    private fun showFilterChoices() = present(
        filterDialog(
            context,
            loader.query,
            openGenres = { withBrowse { lists -> present(genreDialog(context, loader.query.genre, lists.genres) { apply(loader.query.copy(genre = it)) }) } },
            openStudios = { withBrowse { lists -> present(studioDialog(context, loader.query.studio, lists.studios) { apply(loader.query.copy(studio = it)) }) } },
            openYears = { withBrowse { lists -> present(yearDialog(context, loader.query.year, lists.years) { apply(loader.query.copy(year = it)) }) } },
            apply = ::apply,
        ),
    )

    /** Runs [show] with the library's browse lists, reading them once: the filter's sub-menus share them. */
    private fun withBrowse(show: (BrowseFilters) -> Unit) {
        browseLists?.let { show(it); return }
        browseJob?.cancel()
        browseJob = scope.launch {
            try {
                val lists = session.browseFilters(parentId)
                browseLists = lists
                show(lists)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toastPageError()
            }
        }
    }

    private fun present(choices: ChoiceDialog) {
        dialog = choices
        choices.open(view)
    }

    /** Applies a new sort or filter: the grid starts over from the first title. */
    private fun apply(next: LibraryQuery) {
        if (next == loader.query) return
        touched = true
        // Only the sort is remembered for this page; the A to Z jump changes it without coming here
        if (next.sort != loader.query.sort || next.reverse != loader.query.reverse) {
            val key = next.sortKey()
            Prefs.setLibrarySort(context, sortServer, sortPage, key)
            scope.launch {
                try {
                    rawkoon()?.setLibrarySort(sortPage, key)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The local copy keeps it on this TV; the next pick here shares it again
                }
            }
        }
        val browse = next.browseKey()
        if (browse != loader.query.browseKey()) Prefs.setLibraryFilter(context, sortServer, sortPage, browse)
        loader.query = next
        paintButtons()
        loader.reload()
    }

    /** The A to Z column picked [letter]: the grid is sorted by title first if it was not. */
    private fun jumpToLetter(letter: Char) {
        letters.active = letter
        touched = true
        if (loader.query.sort != LibrarySort.TITLE) {
            loader.query = loader.query.copy(sort = LibrarySort.TITLE)
            paintButtons()
            loader.reload(jump = letter)
            return
        }
        loader.jumpTo(letter)
    }

    private fun showMessage(text: String, retry: Boolean) {
        header.clear()
        message.show(text, messageAction(if (retry) ({ loader.reload() }) else null), takeFocus = focusWhenLoaded)
        focusWhenLoaded = false
    }

    private fun showBackdropOf(position: Int) {
        paged[position]?.let(header::show)
        previewClip(paged[position])
        val url = backdropRequest(paged[position]?.backdropUrl)
        if (url == backdropUrl) return
        backdropUrl = url
        mainHandler.removeCallbacks(settleBackdrop)
        mainHandler.postDelayed(settleBackdrop, Tokens.BACKDROP_SETTLE_MS)
    }

    /**
     * "Play all" / "Shuffle" for the grid as it stands: fetches every title the current sort and
     * filter page in (a show as its resume episode), then opens the player on the queue — in
     * grid order from the first title, or shuffled from a random one.
     */
    private fun playGridQueue(shuffled: Boolean) {
        if (queueBusy) return
        queueBusy = true
        scope.launch {
            try {
                val items = PlaybackService(context, session).libraryQueueItems(types, parentId, loader.query)
                val bundle = buildPlayQueue(items, shuffled)
                if (bundle == null) toastPageError() else {
                    activity.push(PlayerScreen(activity, session, bundle.startItem, queue = bundle.queue, queueItems = bundle.itemsById))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toastPageError()
            } finally {
                queueBusy = false
            }
        }
    }

    /** A collection opens its own grid; a movie or show opens its page. */
    private fun open(item: MediaItem) {
        if (kind == Destination.COLLECTIONS && parentId == null) {
            activity.push(LibraryScreen(activity, session, kind, parentId = item.id, collectionTitle = item.title))
        } else {
            openItem(item)
        }
    }

    /**
     * Hands focus to the grid once the posters just loaded are laid out: before that there is no
     * view to take it. Wanted until a poster has it, or someone moved on to something other than
     * the bar and keeps their place.
     */
    private fun focusGridWhenLaidOut() {
        stopWaitingForLayout()
        val listener = ViewTreeObserver.OnGlobalLayoutListener { if (focusGrid()) stopWaitingForLayout() }
        layoutListener = listener
        grid.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    private fun stopWaitingForLayout() {
        val listener = layoutListener ?: return
        layoutListener = null
        val observer = grid.viewTreeObserver
        if (observer.isAlive) observer.removeOnGlobalLayoutListener(listener)
    }

    /** True when the grid does not need focus any more. */
    private fun focusGrid(): Boolean {
        val focus = view.findFocus()
        if (focus != null && !focus.isWithin(bar)) {
            focusWhenLoaded = false
            return true
        }
        val target = grid.focusTarget() ?: return false
        if (!target.requestFocus()) return false
        focusWhenLoaded = false
        return true
    }

    private fun refresh() = loader.refresh(grid.lastPosition, PosterGrid.PREFETCH, message.visibility == View.VISIBLE)

    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (!first) refresh()
    }

    override val livePage get() = LivePage.LIBRARY

    /**
     * Fetches the posters around the focused one again for their marks. A library whose size changed
     * starts over only when focus is off the grid: a grid under the user's hands never jumps.
     */
    override fun onLive(kinds: Set<LiveKind>) {
        loader.refresh(grid.lastPosition, PosterGrid.PREFETCH, message.visibility == View.VISIBLE, restartOnResize = !grid.hasFocus())
    }

    override fun contentFocus(): View? =
        super.contentFocus()?.takeUnless { it.isWithin(grid) } ?: grid.focusTarget() ?: sortButton

    /** The first page may still be on its way: focus goes to the grid as soon as it has posters. */
    override val isRailPage get() = true

    override fun focusDefault() {
        val target = grid.focusTarget()
        if (target != null) target.requestFocus() else focusWhenLoaded = true
    }

    override fun onBack(): Boolean {
        dialog?.takeIf { it.isAttachedToWindow }?.let {
            it.close()
            return true
        }
        return super.onBack()
    }

    override fun destroy() {
        stopWaitingForLayout()
        super.destroy()
    }

    private companion object {
        /** How long the first load waits for the shared sort: Rawkoon on the LAN answers well within it. */
        const val SHARED_SORT_WAIT_MS = 800L

        const val BAR_TOP = 26

        /** The compact header sits under the bar; the first row of art starts at about 172 dp (grid top, padding and ring). */
        const val HEADER_TOP = 70
        const val GRID_TOP = 160

        /** Pulls the bar left of the first poster's art, to offset the first button's own padding. */
        const val BAR_BLEED = 4
        const val TITLE_GAP = 18
        const val BUTTON_GAP = 4
        const val COUNT_GAP = 14

        /** How much of the genre/studio/year list the filter button shows before it cuts off. */
        const val BROWSE_LABEL_MAX = 28
        const val LETTERS_W = 18
        const val LETTERS_TOP = 92
        const val LETTERS_BOTTOM = 26
        const val LETTERS_END = 4
    }
}
