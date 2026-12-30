package cloud.rawkoon.tv.screens

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Fetcher
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.jellyfin.HomeRow
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.JellyfinTooOldException
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.arrangeRows
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.jellyfin.playsRightAway
import cloud.rawkoon.tv.jellyfin.isSessionEnded
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.rawkoon.RawkoonException
import cloud.rawkoon.tv.rawkoon.RawkoonHome
import cloud.rawkoon.tv.rawkoon.RawkoonDiscover
import cloud.rawkoon.tv.rawkoon.RawkoonOutcome
import cloud.rawkoon.tv.rawkoon.ResourceText
import cloud.rawkoon.tv.rawkoon.ShelfCache
import cloud.rawkoon.tv.rawkoon.ShelfRows
import cloud.rawkoon.tv.ui.ShelfCoverCard
import cloud.rawkoon.tv.rawkoon.ShelfSource
import cloud.rawkoon.tv.rawkoon.hasRawkoonSession
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.rawkoon.tmdbBackdrop
import cloud.rawkoon.tv.ui.Card
import cloud.rawkoon.tv.ui.CardMenu
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.Section
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.cardCaption
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.update.InstallState
import cloud.rawkoon.tv.update.Installer
import cloud.rawkoon.tv.update.UpdateCheck
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A profile's home: the backdrop, the header for the focused item, and the rows under it, with the
 * nav rail on the left. Focus moves only touch render properties (glides, ring fades); the header
 * and the backdrop follow once focus rests. The last rows shown are kept on disk, so the page
 * opens at once and refreshes in place.
 */
class HomeScreen(activity: MainActivity, profile: Profile) :
    RowsPage(
        activity,
        JellyfinSession(activity, profile),
        Destination.HOME,
        headerTop = Tokens.HOME_SPOTLIGHT_HEADER_TOP,
        rowsTop = Tokens.HOME_SPOTLIGHT_ROWS_TOP,
    ) {
    private val cache = homeCacheFile(context, profile.id)

    /**
     * The rows last handed to [showHome], before the user's arrangement hides or moves any: what a
     * failed Rawkoon refresh falls back to, and what is saved for the home rows setting to list.
     */
    private var shown = emptyList<HomeRow>()

    private val opener = TitleOpener(this)
    private val text = ResourceText(context)
    private var loadJob: Job? = null
    private var rawkoonJob: Job? = null
    private var backdropJob: Job? = null
    private var spotlightItem: MediaItem? = null
    private var spotlightRowId: String? = null

    /**
     * Backdrops looked up for TMDB cards focused before, by item id; "" for a title with none or
     * whose lookup failed. Rawkoon's request list carries no backdrop, only a title's own page does.
     */
    private val backdrops = LruCache<String, String>(BACKDROP_CACHE)

    /** When the Rawkoon rows last loaded for real ([SystemClock.elapsedRealtime]), 0 before the first time. */
    private var rawkoonLoadedAt = 0L

    /** The token those rows were loaded with: linking another account makes them stale at once. */
    private var rawkoonLoadedWith: String? = null

    /**
     * Up from the top row when a release is waiting: opens Settings on its install button. Settings
     * is otherwise the only place an update shows, and few open it. It takes focus only through
     * [onKey], so no other move (from the rail, along a row) lands on it by geometry.
     */
    private val updatePill = PillButton(context, "", Icon.DOWNLOAD, height = 30).apply {
        visibility = View.GONE
        isFocusable = false
        setOnClickListener { activity.push(SettingsScreen(activity, session.profile.id, toUpdate = true)) }
    }
    private val spotlightEyebrow = label(context, 12f, Tokens.accent, Fonts.bold(context)).apply {
        this.text = string(R.string.home_new_arrivals)
        letterSpacing = 0.08f
        visibility = View.GONE
    }
    private val spotlightAction = PillButton(context, string(R.string.home_open_title), Icon.ARROW_RIGHT, primary = true).apply {
        visibility = View.GONE
        setOnClickListener { spotlightItem?.let(::openTitle) }
    }
    private val updateCheck by lazy { UpdateCheck(context, Fetcher(context)) }

    init {
        backdrop.frameFraction = Tokens.HOME_SPOTLIGHT_FRAME_W
        backdrop.drifts = true
        addOverPage(spotlightEyebrow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(Tokens.CONTENT_START)
            topMargin = context.dp(Tokens.HOME_SPOTLIGHT_EYEBROW_TOP)
        })
        addOverPage(spotlightAction, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(Tokens.CONTENT_START - Tokens.RING_INSET)
            topMargin = context.dp(Tokens.HOME_SPOTLIGHT_ACTION_TOP)
        })
        // Under the clock
        addOverPage(updatePill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply {
            topMargin = context.dp(52)
            marginEnd = context.dp(32 - Tokens.RING_INSET)
        })
        // Say once per session that other Jellyfin apps may drive this TV, and which commands it has
        scope.launch { PlaybackService(context, session).reportCapabilities() }
        load()
    }

    /** Shows the pill while a newer release waits and isn't already installing or waiting for the TV's confirmation. */
    private fun showUpdatePill() {
        val release = updateCheck.pending()?.takeUnless { Installer.running || Installer.state is InstallState.Ready }
        if (release == null && updatePill.hasFocus()) leaveUpdatePill()
        updatePill.visibility = if (release != null) View.VISIBLE else View.GONE
        release?.let { updatePill.label.text = string(R.string.update_pill, it.version) }
    }

    override fun onUpdateChecked() = showUpdatePill()

    private fun leaveUpdatePill() {
        (firstFocus() ?: rows.sections().firstOrNull()?.row?.remembered())?.requestFocus()
        updatePill.isFocusable = false
    }

    private fun load() = refresh(forceRawkoon = false)

    /** The full home refresh; [forceRawkoon]: the server just said something about the requests, so the minute's reuse of the Rawkoon rows doesn't apply. */
    private fun refresh(forceRawkoon: Boolean) {
        hideMessage()
        liveMissed = false
        missedRawkoon = false
        // A refresh that is still under way is out of date as soon as another starts
        loadJob?.cancel()
        rawkoonJob?.cancel()
        loadJob = scope.launch {
            val cached = withContext(Dispatchers.IO) { runCatching { HomeRow.listFromJson(cache.readText()) }.getOrNull() }
            if (cached != null && !hasRows()) showHome(refreshedDates(cached))
            // A watchlist change that lands while this refresh runs isn't in the rows it returns
            val watchlistEdits = RawkoonHome.watchlistEdits
            // Rawkoon is asked at the same time but never waited for: Jellyfin's rows show as soon as they arrive
            val rawkoon = if (!forceRawkoon && rawkoonIsFresh()) null else async { rawkoonOutcome() }
            try {
                app.awaitStop()
                session.requireSupportedServer()
                val jellyfin = session.homeRows(Prefs.homeFetch(context))
                app.launcher.syncAfterHome(profile(), jellyfin)
                val previous = rawkoonRowsOnScreen(cached)
                showHome(RawkoonHome.merge(jellyfin, previous))
                val outcome = rawkoon?.await()
                if (outcome is RawkoonOutcome.Loaded && RawkoonHome.watchlistEdits == watchlistEdits) {
                    rawkoonLoadedAt = SystemClock.elapsedRealtime()
                    RawkoonHome.watchlistChanged = false
                    rawkoonLoadedWith = profile().rawkoonToken
                }
                val fresh = RawkoonHome.merge(jellyfin, outcome?.let { RawkoonHome.rowsFor(it, previous) } ?: previous)
                showHome(fresh)
                saveCache(fresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rawkoon?.cancel()
                val expired = e.isSessionEnded()
                val tooOld = e is JellyfinTooOldException
                // With rows already on screen from the cache, a failed refresh stays silent
                if (expired || tooOld || !hasRows()) {
                    // Cached rows from a server the app no longer supports must not pass as current
                    if (tooOld) clear()
                    val text = string(if (tooOld) R.string.error_jellyfin_old else if (expired) R.string.error_session else R.string.home_error)
                    showMessage(text, messageAction(if (expired) null else ::load), takeFocus = true)
                }
            }
        }
    }

    /** Written aside then swapped in, so the home rows setting never reads half a file. */
    private suspend fun saveCache(rows: List<HomeRow>) = withContext(Dispatchers.IO) {
        runCatching {
            val text = HomeRow.listToJson(rows)
            val partial = File(cache.path + ".tmp")
            partial.writeText(text)
            // A rename that refuses (the cache dir replaced under us, a volume that lost it) falls
            // back to writing in place: the rows are worth more than the swap
            if (!partial.renameTo(cache)) {
                cache.writeText(text)
                partial.delete()
            }
        }
    }

    /** Rows kept from before with their dates worded for today (a cached "Tomorrow" may be a day old). */
    private fun refreshedDates(list: List<HomeRow>) = RawkoonHome.refreshed(list, text, LocalDate.now(), Locale.getDefault())

    /** Coming back to home within a minute reuses the Rawkoon rows on screen instead of asking again. */
    private fun rawkoonIsFresh() = rawkoonLoadedAt != 0L && !RawkoonHome.watchlistChanged && rawkoonLoadedWith == profile().rawkoonToken &&
        SystemClock.elapsedRealtime() - rawkoonLoadedAt < RAWKOON_FRESH_MS

    /** The Rawkoon rows to show until a refresh answers: those on screen, else the cached ones; none without a session. */
    private fun rawkoonRowsOnScreen(cached: List<HomeRow>?): List<HomeRow> {
        if (!profile().hasRawkoonSession(context)) return emptyList()
        return refreshedDates((shown.ifEmpty { cached.orEmpty() }).filter(RawkoonHome::isRawkoonRow))
    }

    /** Read again each time: linking the account from Discover changes the saved profile, not this screen's copy. */
    private fun profile() = app.profiles.get(session.profile.id) ?: session.profile

    /** Home's row of shelves, one cover card per shelf showing now; none when there are no shelves. */
    private suspend fun shelfRows(api: RawkoonDiscover): List<HomeRow> {
        val source = ShelfSource(api, ShelfCache(context, profile().id))
        return listOfNotNull(ShelfRows.homeRow(source.shelves(), string(R.string.nav_shelves)))
    }

    /** The shelves row shows covers, which open the shelf; every other row shows titles. */
    override fun cards(row: HomeRow): List<View> {
        if (row.id != ShelfRows.HOME_ROW_ID) return super.cards(row)
        val items = row.items.associateBy { it.id }
        return ShelfRows.shelvesOf(row).map { shelf ->
            ShelfCoverCard(context, shelf, app.images, { items["shelf-${shelf.id}"]?.let(::preview) }, {
                activity.push(ShelfScreen(activity, session, shelf.id, shelf, underShelves = false))
            })
        }
    }

    /** The Rawkoon rows: Coming soon, My requests and My list, capped so a slow Rawkoon can't hold the home refresh. */
    private suspend fun rawkoonOutcome(): RawkoonOutcome {
        val profile = profile()
        val api = profile.rawkoonDiscover(context) ?: return RawkoonOutcome.NoSession
        return try {
            withTimeoutOrNull(RAWKOON_TIMEOUT_MS) {
                val userId = suspend {
                    profile.rawkoonUserId ?: api.userId().ifBlank { null }?.also { id -> app.profiles.get(profile.id)?.let { app.profiles.save(it.copy(rawkoonUserId = id)) } }
                }
                RawkoonOutcome.Loaded(
                    RawkoonHome.load(api, userId, text, LocalDate.now(), Instant.now(), Locale.getDefault(), shelves = { shelfRows(api) }),
                )
            } ?: RawkoonOutcome.Unavailable
        } catch (e: CancellationException) {
            throw e
        } catch (e: RawkoonException.Unauthorized) {
            // Home never nags about it: Discover is where the account is linked again
            RawkoonOutcome.Refused
        } catch (e: Exception) {
            RawkoonOutcome.Unavailable
        }
    }

    /** Shows [list] as home's rows; an empty answer leaves the rows already there and only fills an empty page. */
    private fun showHome(list: List<HomeRow>) {
        if (list.isEmpty()) {
            if (!hasRows()) showMessage(string(R.string.home_empty), messageAction(::load), takeFocus = true)
            return
        }
        shown = list
        val visible = arrangeRows(list, Prefs.homeOrder(context, session.profile.id), Prefs.homeHidden(context, session.profile.id))
        if (visible.isEmpty()) showEmpty(string(R.string.home_all_hidden)) else show(visible)
    }

    /** A Rawkoon row's card is a TMDB title, which opens its own page, or the library item when it's there. */
    override fun card(item: MediaItem, landscape: Boolean, rowId: String) =
        if (rowId.startsWith("latest:")) {
            // New arrivals get wide artwork on Home, so they read as the featured browse row.
            Card(context, item, true, app.images, ::onFocused, { openTitle(it.item) }, cardCaption(item)).withMenu()
        } else if (item.tmdb != null) {
            Card(context, item, false, app.images, ::onFocused, { openTitle(it.item) }, cardCaption(item)).withMenu()
        } else {
            Card(context, item, landscape, app.images, ::onFocused, { openFromRow(it.item, rowId) }).withMenu(extras = { current -> rowEntries(current, rowId) })
        }

    /** A Continue watching or Next up card's menu also offers to clear it off the row. */
    private fun rowEntries(item: MediaItem, rowId: String): List<CardMenu.Entry> = when {
        rowId == ROW_RESUME -> listOf(CardMenu.Entry(Icon.XMARK, string(R.string.remove_from_resume)) { remove(item, rowId) })
        rowId == ROW_NEXT_UP && item.seriesId != null -> listOf(CardMenu.Entry(Icon.EYE_SLASH, string(R.string.remove_from_next_up)) { remove(item, rowId) })
        else -> emptyList()
    }

    /** Watched state moves cards between Continue watching and Next up; a "My list" change is Rawkoon's row alone. */
    override fun onCardChanged(rawkoon: Boolean) = if (rawkoon) refreshRawkoon() else load()

    /**
     * Takes [item] off its row at once, then reloads so a refresh already under way can't bring it
     * back. Continue watching clears the resume point on Jellyfin; Next up has no server-side hide,
     * so the series is kept in the profile's hidden set until it plays again. An episode leaves
     * Next up too: with its resume point gone, Jellyfin would offer it there next.
     */
    private fun remove(item: MediaItem, rowId: String) {
        val seriesId = item.seriesId
        if (seriesId != null) Prefs.setNextUpHidden(context, session.profile.id, Prefs.nextUpHidden(context, session.profile.id) + seriesId)
        val rest = shown.map { row ->
            when (row.id) {
                ROW_RESUME -> row.copy(items = row.items.filter { it.id != item.id })
                ROW_NEXT_UP -> row.copy(items = row.items.filter { seriesId == null || it.seriesId != seriesId })
                else -> row
            }
        }.filter { it.items.isNotEmpty() }
        // An empty list leaves the rows on screen, so the last card goes with a clear
        if (rest.isEmpty()) clear()
        showHome(rest)
        scope.launch {
            saveCache(rest)
            if (rowId == ROW_RESUME) {
                try {
                    session.clearResume(item.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Toast.makeText(context, R.string.action_failed, Toast.LENGTH_SHORT).show()
                }
            }
            load()
        }
    }

    /** Opens a library card, or plays it at once when the setting asks for it in this row. */
    private fun openFromRow(item: MediaItem, rowId: String) {
        if (playsRightAway(Prefs.continueOpen(context), rowId, item)) activity.push(PlayerScreen(activity, session, item)) else openItem(item)
    }

    /** A TMDB card without a backdrop (a request) looks its title's up once focus rests, so it doesn't cost a call per card. */
    override fun onFocused(card: Card) {
        super.onFocused(card)
        val rowId = generateSequence(card.parent as? View) { it.parent as? View }
            .filterIsInstance<Section>()
            .firstOrNull()?.id
            ?.takeIf { it.startsWith("latest:") }
        spotlightItem = card.item.takeIf { rowId != null }
        spotlightRowId = rowId
        showSpotlight(rowId != null)
        backdropJob?.cancel()
        val item = card.item
        val tmdbId = item.tmdb?.id ?: return
        if (item.backdropUrl != null) return
        backdrops.get(item.id)?.let { return useBackdrop(it.ifEmpty { null }, now = false) }
        val api = profile().rawkoonDiscover(context) ?: return
        backdropJob = scope.launch {
            delay(Tokens.BACKDROP_SETTLE_MS)
            val url = try {
                api.modal(item.kind != MediaItem.Kind.SERIES, tmdbId).backdropUrl.let(::tmdbBackdrop).orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed lookup is not "no backdrop": leave it uncached so the next focus asks again
                return@launch useBackdrop(null, now = true)
            }
            backdrops.put(item.id, url)
            // Only the card still focused takes it: focus may have moved on or the rows been rebuilt
            if (rows.hasFocus() && (rows.findFocus() as? Card)?.item?.id == item.id) useBackdrop(url.ifEmpty { null }, now = true)
        }
    }

    override fun onRowsReplaced() {
        backdropJob?.cancel()
        // The spotlight action sits outside the rows: keep it and its title while it holds focus, so
        // a refresh never hands focus to a card (and its header and clip) behind the user's back.
        if (spotlightAction.hasFocus()) return
        clearSpotlight()
    }

    /** Shows or hides the new-arrivals eyebrow and action for the focused title. */
    private fun showSpotlight(visible: Boolean) {
        spotlightEyebrow.visibility = if (visible) View.VISIBLE else View.GONE
        spotlightAction.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun clearSpotlight() {
        spotlightItem = null
        spotlightRowId = null
        showSpotlight(false)
    }

    /** Opens [item]'s page, or its Rawkoon TMDB page when the library doesn't hold it. */
    private fun openTitle(item: MediaItem) {
        if (item.tmdb != null) opener.open(item, preferLibrary = item.tmdb.inLibrary) else openItem(item)
    }

    override fun destroy() {
        backdropJob?.cancel()
        rawkoonJob?.cancel()
        super.destroy()
    }

    /**
     * Every key holds the backdrop's zoom, so it never runs during a glide. Up from the top row goes
     * to the update pill when it shows, and Down from the pill back to the row; the pill sits apart
     * from the rows, where the focus search can't be trusted to find it.
     */
    override fun onKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        backdrop.holdDrift()
        if (spotlightAction.hasFocus()) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> focusSpotlightItem()
                KeyEvent.KEYCODE_DPAD_LEFT -> rail.activeItem()?.requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
                KeyEvent.KEYCODE_DPAD_UP -> if (updatePill.visibility == View.VISIBLE) {
                    updatePill.isFocusable = true
                    updatePill.requestFocus()
                }
                else -> return false
            }
            return true
        }
        if (updatePill.hasFocus()) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (spotlightAction.visibility == View.VISIBLE) spotlightAction.requestFocus() else leaveUpdatePill()
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
                else -> return false
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && rows.hasFocus()) {
            val focused = rows.findFocus() as? Card
            if (focused?.item?.id == spotlightItem?.id && spotlightAction.visibility == View.VISIBLE) {
                spotlightAction.requestFocus()
                return true
            }
            if (updatePill.visibility == View.VISIBLE && rows.sections().firstOrNull()?.row?.hasFocus() == true) {
                updatePill.isFocusable = true
                updatePill.requestFocus()
                return true
            }
        }
        return false
    }

    /** The spotlight action returns to the exact new title that supplied its artwork and details. */
    private fun focusSpotlightItem() {
        val id = spotlightItem?.id
        val card = rows.sections().firstOrNull { it.id == spotlightRowId }
            ?.row?.cards()?.filterIsInstance<Card>()?.firstOrNull { it.item.id == id }
        (card ?: firstFocus())?.requestFocus()
    }

    /** Home keeps the header where it was when rows change under the rail. */
    override val previewsFirstItem get() = false

    override fun focusDefault() {
        rows.sections().firstOrNull()?.row?.restoreFocus()
    }

    /** Coming back to home (from a page or the player): refresh in place, keeping focus. */
    override fun onShown(first: Boolean) {
        super.onShown(first)
        showUpdatePill()
        if (!first) {
            // Row settings changed meanwhile show at once, from the rows already loaded
            if (shown.isNotEmpty()) showHome(shown)
            load()
        }
    }

    /** A new visit gets a fresh home, so titles added meanwhile are there. */
    override fun onLongAbsence() {
        super.onLongAbsence()
        load()
    }

    override val livePage get() = LivePage.HOME

    /**
     * Watched state, progress or new items changed on Jellyfin: the same in-place refresh as coming
     * back. Rawkoon news alone (a title landed, a request changed) asks Rawkoon again and leaves
     * Jellyfin's rows as they are. Restarting a running refresh on every event could keep a slow
     * Home from ever finishing, so an event during one is kept and answered once it is done.
     */
    override fun onLive(kinds: Set<LiveKind>) {
        val rawkoon = kinds.any { it.fromRawkoon }
        if (loadJob?.isActive == true) {
            liveMissed = true
            missedRawkoon = missedRawkoon || rawkoon
            loadJob?.invokeOnCompletion { cause -> if (cause == null) mainHandler.post { if (liveMissed) refresh(forceRawkoon = missedRawkoon) } }
        } else if (kinds.any { !it.fromRawkoon } || shown.isEmpty()) {
            refresh(forceRawkoon = rawkoon)
        } else {
            refreshRawkoon()
        }
    }

    private var liveMissed = false
    private var missedRawkoon = false

    /** The Rawkoon rows: Coming soon, My requests and My list again, merged into the rows on screen. */
    private fun refreshRawkoon() {
        rawkoonJob?.cancel()
        rawkoonJob = scope.launch {
            val watchlistEdits = RawkoonHome.watchlistEdits
            val outcome = rawkoonOutcome()
            if (outcome is RawkoonOutcome.Loaded && RawkoonHome.watchlistEdits == watchlistEdits) {
                rawkoonLoadedAt = SystemClock.elapsedRealtime()
                RawkoonHome.watchlistChanged = false
                rawkoonLoadedWith = profile().rawkoonToken
            }
            val jellyfin = shown.filterNot(RawkoonHome::isRawkoonRow)
            val fresh = RawkoonHome.merge(jellyfin, RawkoonHome.rowsFor(outcome, shown.filter(RawkoonHome::isRawkoonRow)))
            showHome(fresh)
            saveCache(fresh)
        }
    }

    /** Back on the page goes to the rail, as in Wholphin; Back on the rail leaves the app. */
    override fun onBack(): Boolean {
        if (rail.isOpen) {
            activity.finish()
        } else {
            rail.activeItem()?.requestFocus()
        }
        return true
    }

    private companion object {
        /** The most a home refresh waits for Rawkoon (its requests row looks up each approved request's state). */
        const val RAWKOON_TIMEOUT_MS = 8_000L

        /** How long loaded Rawkoon rows are reused before a refresh asks again. */
        const val RAWKOON_FRESH_MS = 60_000L
        const val BACKDROP_CACHE = 100
        const val ROW_RESUME = "resume"
        const val ROW_NEXT_UP = "nextup"
    }
}

/** Where a profile's last home rows are kept: the home reads them first, and the home rows setting lists them. */
fun homeCacheFile(context: Context, profileId: String) = File(context.cacheDir, "home-$profileId.json")
