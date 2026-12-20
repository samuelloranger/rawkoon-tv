package cloud.rawkoon.tv.screens

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.MediaVersion
import cloud.rawkoon.tv.jellyfin.Trailer
import cloud.rawkoon.tv.jellyfin.chooseTrailer
import cloud.rawkoon.tv.jellyfin.trailers
import cloud.rawkoon.tv.rawkoon.RawkoonHome
import cloud.rawkoon.tv.rawkoon.ShelfForbidden
import cloud.rawkoon.tv.rawkoon.ShelfMembership
import cloud.rawkoon.tv.rawkoon.ShelfOrder
import cloud.rawkoon.tv.rawkoon.hasRawkoonSession
import cloud.rawkoon.tv.rawkoon.rawTmdbImage
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.ui.CardMenu
import cloud.rawkoon.tv.ui.ChoiceDialog
import cloud.rawkoon.tv.ui.Icon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.ImageType

/** What a card's menu can do with its item. */
enum class CardAction {
    PLAY, RESUME, START_OVER, PLAY_VERSION, TRAILER, MARK_WATCHED, MARK_UNWATCHED, ADD_FAVORITE, REMOVE_FAVORITE, ADD_TO_LIST, REMOVE_FROM_LIST, GO_TO_SHOW,
    CHANGE_POSTER, CHANGE_BACKGROUND, CHANGE_LOGO, ADD_TO_SHELF,
}

/**
 * The actions a card's menu offers for [item], in order: play or resume (and start over) for what
 * plays on its own, a version choice when [hasVersions] says the title is held as more than one
 * file, the trailer when [hasTrailer] says the title has one, watched and favorite for
 * anything in the library, "My list" for a movie or a show when [inList] is known (null: no
 * Rawkoon, or no TMDB id), and the show for an episode or a season. With [canEditArt] (a server
 * administrator) a movie or show can change its poster, background and logo, a season its poster;
 * with [canEditShelves] (a Rawkoon administrator) a library movie or show can join a shelf. A TMDB
 * title from Rawkoon is not in the library: only "My list" applies to it. [hasVersions] defaults
 * to what the item itself carries; a menu that asked the server separately passes what it learned.
 */
fun cardActions(
    item: MediaItem,
    inList: Boolean?,
    canEditArt: Boolean = false,
    canEditShelves: Boolean = false,
    hasTrailer: Boolean = false,
    hasVersions: Boolean = item.hasMultipleVersions,
): List<CardAction> = buildList {
    val list = when (inList) {
        true -> CardAction.REMOVE_FROM_LIST
        false -> CardAction.ADD_TO_LIST
        null -> null
    }
    if (item.tmdb != null) {
        list?.let(::add)
        return@buildList
    }
    val kind = item.kind
    if (kind == MediaItem.Kind.OTHER) return@buildList
    if (kind == MediaItem.Kind.MOVIE || kind == MediaItem.Kind.EPISODE) {
        if (item.resumeMs > 0) {
            add(CardAction.RESUME)
            add(CardAction.START_OVER)
        } else {
            add(CardAction.PLAY)
        }
    }
    // A show's versions are its episodes', so only what plays on its own offers the choice
    if (hasVersions && (kind == MediaItem.Kind.MOVIE || kind == MediaItem.Kind.EPISODE)) add(CardAction.PLAY_VERSION)
    // A season and an episode have no trailer of their own: the show's is on the show
    if (hasTrailer && (kind == MediaItem.Kind.MOVIE || kind == MediaItem.Kind.SERIES)) add(CardAction.TRAILER)
    add(if (item.played) CardAction.MARK_UNWATCHED else CardAction.MARK_WATCHED)
    add(if (item.favorite) CardAction.REMOVE_FAVORITE else CardAction.ADD_FAVORITE)
    if (kind == MediaItem.Kind.MOVIE || kind == MediaItem.Kind.SERIES) {
        list?.let(::add)
        // A shelf holds library titles by TMDB id, so a title without one has nothing to add
        if (canEditShelves && item.libraryTmdbId != null) add(CardAction.ADD_TO_SHELF)
    }
    if ((kind == MediaItem.Kind.EPISODE || kind == MediaItem.Kind.SEASON) && item.seriesId != null) add(CardAction.GO_TO_SHOW)
    if (canEditArt && kind != MediaItem.Kind.EPISODE) {
        add(CardAction.CHANGE_POSTER)
        if (kind != MediaItem.Kind.SEASON) add(CardAction.CHANGE_BACKGROUND)
        // Seasons and episodes are drawn with the show's logo: only the show has one to change
        if (kind == MediaItem.Kind.MOVIE || kind == MediaItem.Kind.SERIES) add(CardAction.CHANGE_LOGO)
    }
}

/** Applies a change (or its undo) to the page's copy of the item with this id, wherever it is now. */
typealias Changed = (id: String, change: (MediaItem) -> MediaItem) -> Unit

/** The title as "My list" keys it, movie or show and its TMDB id; null for what can't be in the list. */
data class ListKey(val isMovie: Boolean, val tmdbId: Int)

fun listKey(item: MediaItem): ListKey? {
    item.tmdb?.let { return ListKey(item.kind != MediaItem.Kind.SERIES, it.id) }
    if (item.kind != MediaItem.Kind.MOVIE && item.kind != MediaItem.Kind.SERIES) return null
    return item.libraryTmdbId?.let { ListKey(item.kind == MediaItem.Kind.MOVIE, it) }
}

/** The menu's subtitle: "S1 · E3 · Title" for an episode, the year (or a TMDB title's date) for the rest. */
fun cardMenuSubtitle(item: MediaItem): String? = when {
    item.tmdb != null -> item.tmdb.subtitle ?: item.year?.toString()
    item.kind == MediaItem.Kind.EPISODE -> listOfNotNull(item.episodeLabel, item.title).joinToString(" · ")
    else -> item.year?.toString()
}

/**
 * Opens a card's menu and runs what is picked, for every card of a page. Changes show at once
 * through the page's `changed` and go back, with a message, if the server refuses. Whether a
 * title is in "My list" is one read of the watchlist, kept for a minute unless the list changes.
 */
class CardMenus(private val screen: RailScreen) {
    private val context = screen.context
    private var menu: CardMenu? = null
    private var watchlist: Set<ListKey>? = null
    private var watchlistAt = 0L

    /** [RawkoonHome.watchlistEdits] when [watchlist] was asked for: any change since, here or on a title page, voids it. */
    private var watchlistEdits = -1
    private var listBusy = false

    /** Whether the Rawkoon account may edit shelves; null until the bootstrap or a refused call says. */
    private var shelvesAdmin: Boolean? = null
    private var shelvesBusy = false

    /** What each title's trailers are, by item id: a menu asks once per title, then knows whether to offer one. */
    private val trailerCache = mutableMapOf<String, List<Trailer>>()

    /** What each title's versions are, by item id, asked the same way as the trailers. */
    private val versionsCache = mutableMapOf<String, List<MediaVersion>>()

    /** The version picker, while it is up: Back must close it before the page under it goes back. */
    private var versionDialog: ChoiceDialog? = null

    init {
        // Asked once, ahead of the first long-press: the art entries only show for an administrator
        screen.scope.launch { screen.session.loadCanEditArt() }
        val profile = screen.app.profiles.get(screen.session.profile.id) ?: screen.session.profile
        shelvesAdmin = profile.rawkoonAdmin
        // An account linked before the app knew the flag: ask the server once
        if (shelvesAdmin == null && profile.hasRawkoonSession(context)) screen.scope.launch { refreshShelvesAdmin() }
    }

    /**
     * Long-press OK or Menu on [card] opens its menu. [item] reads the card's current item (null:
     * not loaded yet); [extras] are the page's own actions for it, after the shared ones; [changed]
     * applies a change (or its undo) to the page's copy of an item, found by id: a grid cell may
     * show another title by the time the server answers.
     */
    fun attach(card: View, item: () -> MediaItem?, extras: (MediaItem) -> List<CardMenu.Entry> = { emptyList() }, changed: Changed = { _, _ -> }) {
        val open = { item()?.let { open(card, it, extras(it), changed) } }
        card.setOnLongClickListener {
            open()
            true
        }
        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_MENU) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP) open()
            true
        }
    }

    /**
     * Opens [item]'s menu beside [anchor], a page's "…" button, without the actions in [skip]: the
     * page has buttons of its own for those.
     */
    fun openFor(anchor: View, item: MediaItem, skip: Set<CardAction>, changed: Changed) = open(anchor, item, emptyList(), changed, skip)

    /** Whether [item]'s menu has anything besides [skip]; a page hides its "…" button otherwise. */
    fun offers(item: MediaItem, skip: Set<CardAction>) = cardActions(item, inList = null, canEditArt = screen.session.canEditArt == true).any { it !in skip }

    /** Closes an open menu or version picker; true when there was one. */
    fun close(): Boolean {
        versionDialog?.takeIf { it.isAttachedToWindow }?.let {
            it.close()
            return true
        }
        // One still fading out takes Back too: the page under it must not go back meanwhile
        val open = menu?.takeIf { it.isAttachedToWindow } ?: return false
        open.close()
        return true
    }

    /**
     * The version picker over the page: one row per file, the server's first (the default
     * Play would use) checked, and picking one plays [item] from that file — the chosen id is
     * what the player asks Jellyfin for, and what its track and quality restarts stay on.
     * Nothing to choose between, no picker.
     */
    fun openVersions(item: MediaItem, versions: List<MediaVersion>) {
        if (versions.size <= 1) return
        val choices = versions.mapIndexed { index, version ->
            version.label().ifBlank { context.getString(R.string.media_version_number, index + 1) } to { play(item, version.id) }
        }
        versionDialog = ChoiceDialog(
            context,
            context.getString(R.string.play_version),
            choices,
            subtitle = item.title.takeIf { it != item.headerTitle },
        ).also {
            it.onClosed = { if (versionDialog === it) versionDialog = null }
            it.open(screen.view)
        }
    }

    private fun open(card: View, item: MediaItem, extras: List<CardMenu.Entry>, changed: Changed, skip: Set<CardAction> = emptySet()) {
        if (menu?.isAttachedToWindow == true || !card.isAttachedToWindow) return
        val key = listKey(item).takeIf { CardAction.ADD_TO_LIST !in skip }
        val api = rawkoon()
        val known = key?.let { k -> freshWatchlist()?.let { k in it } }
        val trailers = trailerCache[item.id]
        val versions = versionsCache[item.id] ?: item.versions
        val entries = cardActions(
            item, known, screen.session.canEditArt == true, shelvesAdmin == true,
            hasTrailer = !trailers.isNullOrEmpty(), hasVersions = versions.size > 1,
        ).filter { it !in skip }.map { entry(it, item, key, changed, trailers.orEmpty(), card, versions) } + extras
        val lookUp = key != null && api != null && known == null
        if (entries.isEmpty() && !lookUp) return
        // A title whose only action is "My list" waits for the list: an empty menu would only flash
        val shown = if (entries.isNotEmpty()) show(card, item, entries) else null
        if (shown != null && screen.session.canEditArt == null) addArtWhenKnown(shown, item, key, changed)
        if (shown != null) addTrailerWhenKnown(shown, item)
        if (shown != null) addVersionsWhenKnown(shown, item, skip)
        if (!lookUp) return
        val edits = RawkoonHome.watchlistEdits
        screen.scope.launch {
            val list = try {
                api!!.watchlist().map { ListKey(it.isMovie, it.tmdbId) }.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            watchlist = list
            watchlistAt = SystemClock.elapsedRealtime()
            watchlistEdits = edits
            val action = if (key!! in list) CardAction.REMOVE_FROM_LIST else CardAction.ADD_TO_LIST
            val entry = entry(action, item, key, changed)
            when {
                shown != null -> shown.add(entry)
                card.isAttachedToWindow && card.hasFocus() && menu?.isAttachedToWindow != true -> show(card, item, listOf(entry))
            }
        }
    }

    /** The account's policy wasn't read yet (or the read failed): asks now, and adds the artwork entries if it may change them. */
    private fun addArtWhenKnown(shown: CardMenu, item: MediaItem, key: ListKey?, changed: Changed) {
        val art = cardActions(item, null, canEditArt = true) - cardActions(item, null, canEditArt = false).toSet()
        if (art.isEmpty()) return
        screen.scope.launch {
            if (screen.session.loadCanEditArt() == true) art.forEach { shown.add(entry(it, item, key, changed)) }
        }
    }

    /**
     * A movie's or a show's trailer costs its own read: the entry joins the menu once the server
     * says there is one, like the artwork entries above. A title read once is not asked again.
     */
    private fun addTrailerWhenKnown(shown: CardMenu, item: MediaItem) {
        if (item.kind != MediaItem.Kind.MOVIE && item.kind != MediaItem.Kind.SERIES) return
        if (trailerCache.containsKey(item.id)) return
        screen.scope.launch {
            val found = try {
                screen.session.trailers(item.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            trailerCache[item.id] = found
            val trailer = chooseTrailer(found) ?: return@launch
            shown.add(CardMenu.Entry(Icon.FILM, screen.string(R.string.title_trailer)) { openTrailer(screen.activity, screen.session, trailer) })
        }
    }

    /**
     * A movie's or an episode's versions cost their own read when the item didn't carry them:
     * the entry joins the menu once the server says there is more than one file, like the
     * trailer entry above. A title read once — even read as single-source — is not asked again.
     */
    private fun addVersionsWhenKnown(shown: CardMenu, item: MediaItem, skip: Set<CardAction>) {
        // The skip set is what the page's own buttons already do: the "…" menu never repeats them
        if (CardAction.PLAY_VERSION in skip) return
        if (item.kind != MediaItem.Kind.MOVIE && item.kind != MediaItem.Kind.EPISODE) return
        if (item.versions.isNotEmpty() || versionsCache.containsKey(item.id)) return
        screen.scope.launch {
            val found = try {
                screen.session.versions(item.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            versionsCache[item.id] = found
            if (found.size > 1) {
                shown.add(CardMenu.Entry(Icon.LAYERS, screen.string(R.string.play_version)) { openVersions(item, found) })
            }
        }
    }

    private fun show(card: View, item: MediaItem, entries: List<CardMenu.Entry>): CardMenu =
        CardMenu(context, item.headerTitle, cardMenuSubtitle(item), entries).also {
            menu = it
            it.onClosed = { if (menu === it) menu = null }
            it.fallbackFocus = { screen.contentFocus() }
            it.open(screen.view, card)
        }

    private fun freshWatchlist() = watchlist?.takeIf { SystemClock.elapsedRealtime() - watchlistAt < WATCHLIST_FRESH_MS && watchlistEdits == RawkoonHome.watchlistEdits }

    private fun rawkoon() = (screen.app.profiles.get(screen.session.profile.id) ?: screen.session.profile).rawkoonDiscover(context)

    /** Asks the server whether this account may edit shelves, and remembers the answer on the profile. */
    private suspend fun refreshShelvesAdmin() {
        val api = rawkoon() ?: return
        val admin = try {
            api.bootstrap().isAdmin
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        } ?: return
        shelvesAdmin = admin
        val profile = screen.app.profiles.get(screen.session.profile.id) ?: return
        screen.app.profiles.save(profile.copy(rawkoonAdmin = admin))
    }

    /**
     * The second menu: the shelves that take titles by hand, each with a check when it already
     * holds [item]. Picking one adds or removes the title and says so.
     */
    private fun openShelves(card: View, item: MediaItem) {
        val api = rawkoon() ?: return failed()
        val tmdbId = item.libraryTmdbId ?: return failed()
        if (shelvesBusy) return
        shelvesBusy = true
        screen.scope.launch {
            try {
                val manual = api.shelvesForTitle(tmdbId, item.kind == MediaItem.Kind.MOVIE).filter { it.order == ShelfOrder.MANUAL }
                if (manual.isEmpty()) {
                    Toast.makeText(context, R.string.rk_shelf_none, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                showShelves(card, item, tmdbId, manual)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ShelfForbidden) {
                // Not an administrator after all: the entry goes from every menu from now on
                shelvesAdmin = false
                screen.app.profiles.get(screen.session.profile.id)?.let { screen.app.profiles.save(it.copy(rawkoonAdmin = false)) }
                failed()
            } catch (e: Exception) {
                failed()
            } finally {
                shelvesBusy = false
            }
        }
    }

    private fun showShelves(card: View, item: MediaItem, tmdbId: Int, shelves: List<ShelfMembership>) {
        val entries = shelves.map { membership ->
            val glyph = if (membership.holds) Icon.CHECK else Icon.PLUS
            CardMenu.Entry(glyph, membership.name) { toggleShelf(item, tmdbId, membership) }
        }
        CardMenu(context, screen.string(R.string.rk_shelf_add), item.title, entries).also {
            menu = it
            it.onClosed = { if (menu === it) menu = null }
            it.fallbackFocus = { screen.contentFocus() }
            it.open(screen.view, card)
        }
    }

    /** Adds [item] to a shelf it lacks, or takes it off the one it is on. */
    private fun toggleShelf(item: MediaItem, tmdbId: Int, membership: ShelfMembership) {
        val api = rawkoon() ?: return failed()
        if (shelvesBusy) return
        shelvesBusy = true
        screen.scope.launch {
            try {
                if (membership.holds) {
                    api.removeFromShelf(membership.id, membership.entryId ?: return@launch)
                } else {
                    api.addToShelf(membership.id, tmdbId, item.kind == MediaItem.Kind.MOVIE)
                }
                val message = if (membership.holds) R.string.rk_shelf_removed else R.string.rk_shelf_added
                Toast.makeText(context, screen.string(message, membership.name), Toast.LENGTH_SHORT).show()
                screen.onCardChanged(rawkoon = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ShelfForbidden) {
                shelvesAdmin = false
                failed()
            } catch (e: Exception) {
                failed()
            } finally {
                shelvesBusy = false
            }
        }
    }

    private fun entry(
        action: CardAction,
        item: MediaItem,
        key: ListKey?,
        changed: Changed,
        trailers: List<Trailer> = emptyList(),
        shelfAnchor: View? = null,
        versions: List<MediaVersion> = item.versions,
    ): CardMenu.Entry {
        fun e(glyph: String, text: Int, run: () -> Unit) = CardMenu.Entry(glyph, screen.string(text), run)
        return when (action) {
            CardAction.PLAY -> e(Icon.PLAY, R.string.play) { play(item) }
            CardAction.RESUME -> e(Icon.PLAY, R.string.resume) { play(item) }
            CardAction.START_OVER -> e(Icon.REWIND, R.string.card_start_over) { play(item.copy(resumeMs = 0, progress = null)) }
            CardAction.PLAY_VERSION -> e(Icon.LAYERS, R.string.play_version) { openVersions(item, versions) }
            CardAction.TRAILER -> e(Icon.FILM, R.string.title_trailer) {
                chooseTrailer(trailers)?.let { openTrailer(screen.activity, screen.session, it) }
            }
            CardAction.MARK_WATCHED -> e(Icon.CHECK, R.string.card_mark_watched) { setPlayed(item, true, changed) }
            CardAction.MARK_UNWATCHED -> e(Icon.EYE_SLASH, R.string.card_mark_unwatched) { setPlayed(item, false, changed) }
            CardAction.ADD_FAVORITE -> e(Icon.HEART, R.string.card_add_favorite) { setFavorite(item, true, changed) }
            CardAction.REMOVE_FAVORITE -> e(Icon.HEART_CRACK, R.string.card_remove_favorite) { setFavorite(item, false, changed) }
            CardAction.ADD_TO_LIST -> e(Icon.BOOKMARK, R.string.rk_watchlist_add) { setInList(item, key ?: return@e, true) }
            CardAction.REMOVE_FROM_LIST -> e(Icon.XMARK, R.string.card_remove_from_list) { setInList(item, key ?: return@e, false) }
            CardAction.GO_TO_SHOW -> e(Icon.TV, R.string.card_go_to_show) { goToShow(item) }
            CardAction.CHANGE_POSTER -> e(Icon.IMAGE, R.string.card_change_poster) { changeArt(item, ImageType.PRIMARY, changed) }
            CardAction.CHANGE_BACKGROUND -> e(Icon.IMAGES, R.string.card_change_background) { changeArt(item, ImageType.BACKDROP, changed) }
            CardAction.CHANGE_LOGO -> e(Icon.PEN, R.string.title_change_logo) { changeArt(item, ImageType.LOGO, changed) }
            CardAction.ADD_TO_SHELF -> e(Icon.PLUS, R.string.rk_shelf_add) { shelfAnchor?.let { openShelves(it, item) } }
        }
    }

    /** Plays [item]; [mediaSourceId] names the version picked for it, null for the server's default. */
    private fun play(item: MediaItem, mediaSourceId: String? = null) =
        screen.activity.push(PlayerScreen(screen.activity, screen.session, item, initialMediaSourceId = mediaSourceId))

    /** Marking watched clears the resume point on the server: the card loses its bar at once. */
    private fun setPlayed(item: MediaItem, played: Boolean, changed: Changed) {
        changed(item.id) { if (played) it.copy(played = true, progress = null, resumeMs = 0) else it.copy(played = false) }
        screen.scope.launch {
            try {
                screen.session.setPlayed(item.id, played)
                screen.onCardChanged(rawkoon = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Put back only this field: another action may have changed the item meanwhile
                changed(item.id) { it.copy(played = item.played, progress = item.progress, resumeMs = item.resumeMs) }
                failed()
            }
        }
    }

    private fun setFavorite(item: MediaItem, favorite: Boolean, changed: Changed) {
        changed(item.id) { it.copy(favorite = favorite) }
        screen.scope.launch {
            try {
                screen.session.setFavorite(item.id, favorite)
                screen.onCardChanged(rawkoon = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                changed(item.id) { it.copy(favorite = item.favorite) }
                failed()
            }
        }
    }

    private fun setInList(item: MediaItem, key: ListKey, wanted: Boolean) {
        val api = rawkoon() ?: return failed()
        if (listBusy) return
        listBusy = true
        // Set before the call: leaving the page cancels it after the server may already have the change
        RawkoonHome.watchlistChanged = true
        screen.scope.launch {
            try {
                if (wanted) {
                    api.addToWatchlist(key.isMovie, key.tmdbId, item.title, item.tmdb?.let { rawTmdbImage(item.posterUrl) }, item.overview.ifEmpty { null }, item.year, item.communityRating?.toDouble())
                } else {
                    api.removeFromWatchlist(key.isMovie, key.tmdbId)
                }
                screen.onCardChanged(rawkoon = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed()
            } finally {
                listBusy = false
            }
        }
    }

    /** Opens the picker; the card takes the new image URLs as soon as the server has the image. */
    private fun changeArt(item: MediaItem, type: ImageType, changed: Changed) {
        screen.activity.push(
            ArtworkScreen(screen.activity, screen.session, item, type) { updated ->
                changed(item.id) { it.copy(posterUrl = updated.posterUrl, thumbUrl = updated.thumbUrl, backdropUrl = updated.backdropUrl, logoUrl = updated.logoUrl) }
                screen.onCardChanged(rawkoon = false)
            },
        )
    }

    private fun goToShow(item: MediaItem) {
        val seriesId = item.seriesId ?: return
        screen.scope.launch {
            try {
                val show = screen.session.details(seriesId).item
                screen.activity.push(DetailsScreen(screen.activity, screen.session, show))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed()
            }
        }
    }

    private fun failed() = Toast.makeText(context, R.string.action_failed, Toast.LENGTH_SHORT).show()

    private companion object {
        /** How long a read of the watchlist answers "is it in My list?" before the menu asks again. */
        const val WATCHLIST_FRESH_MS = 60_000L
    }
}
