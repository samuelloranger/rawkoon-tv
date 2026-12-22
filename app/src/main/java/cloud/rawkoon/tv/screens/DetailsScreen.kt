package cloud.rawkoon.tv.screens

import android.widget.Toast
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.Details
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaInfo
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.Trailer
import cloud.rawkoon.tv.jellyfin.chooseTrailer
import cloud.rawkoon.tv.jellyfin.extras
import cloud.rawkoon.tv.jellyfin.trailers
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.playback.buildPlayQueue
import cloud.rawkoon.tv.rawkoon.RawkoonHome
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.ui.Card
import cloud.rawkoon.tv.ui.Chip
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.PersonCard
import cloud.rawkoon.tv.ui.Rows
import cloud.rawkoon.tv.ui.Section
import cloud.rawkoon.tv.ui.TitleBlock
import cloud.rawkoon.tv.ui.backdropRequest
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.fill
import cloud.rawkoon.tv.ui.kindChip
import cloud.rawkoon.tv.ui.showCountChips
import cloud.rawkoon.tv.ui.yearChip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * A movie's or a show's page, as in Wholphin: the poster, the logo, the meta line, genres and
 * overview, the actions, then the seasons (for a show), the cast, the title's extras (when it has
 * any) and similar titles. The page glides up as focus moves down into the rows.
 */
class DetailsScreen(activity: MainActivity, session: JellyfinSession, private val start: MediaItem) :
    RailScreen(activity, session, if (start.kind == MediaItem.Kind.SERIES) Destination.SHOWS else Destination.MOVIES) {
    private val page = Rows(context)
    private val block = TitleBlock(context, app.images) { alive }
    private val actions = ActionBar(this)
    private var item = start
    /** What the last read said: the genres and studio its chips and tags are worded with. */
    private var lastDetails: Details? = null
    /** A show's episode total as the last read reported it; null until known, or when the server omits it. */
    private var episodeCount: Int? = null
    /** Whether a read has landed: until then a null [episodeCount] means unknown, not omitted. */
    private var playabilityLoaded = false
    /** The trailer the page offers, when the title has one. */
    private var trailer: Trailer? = null
    /** A show's files across its episodes; a movie's file comes with the item. */
    private var showMedia: MediaInfo? = null
    private var loadJob: Job? = null
    private var refreshJob: Job? = null
    private var versionsJob: Job? = null

    /** A queue fetch under way: a second press while it runs opens no second player. */
    private var queueBusy = false

    /** Whether Rawkoon's watchlist holds the title; null until known, or when the page has no way to ask. */
    private var inList: Boolean? = null
    private var listBusy = false

    init {
        page.column.setPadding(0, 0, 0, context.dp(200))
        page.anchor = context.dp(34)
        content.addView(page, fill())
        block.setActions(actions.view)
        actions.onWatchlist = ::toggleWatchlist
        actions.onTrailer = { trailer?.let { openTrailer(activity, session, it) } }
        actions.onPlayAll = { playQueue(shuffled = false) }
        actions.onShuffle = { playQueue(shuffled = true) }
        // Play and its queue pills wait until the read says whether there is anything to play:
        // a show with no episodes in the library never offers them (see [updatePlayability])
        updatePlayability()
        // New artwork from "…" shows on the page at once; the toggles leave the image URLs alone
        actions.onChanged = { id, change ->
            if (id == item.id) {
                val updated = change(item)
                if (updated.posterUrl != item.posterUrl) block.setPoster(updated.posterUrl, fillWidth = true)
                if (updated.backdropUrl != item.backdropUrl) backdrop.show(backdropRequest(updated.backdropUrl))
                // A new logo is the whole top block worded again: the logo's box is fixed, its image is not
                if (updated.logoUrl != item.logoUrl) block.bind(updated.title, updated.logoUrl, metaChips(updated, lastDetails), tags(lastDetails), updated.overview)
                item = updated
            }
        }
        page.column.addView(block, TitleBlock.params(context))
        showItem(start, null)
        backdrop.show(backdropRequest(start.backdropUrl))
        load()
    }

    /** Fills the top block; [details] adds the genres, the studio and a show's span when it arrives. */
    private fun showItem(item: MediaItem, details: Details?) {
        this.item = item
        this.lastDetails = details
        block.setPoster(item.posterUrl, fillWidth = true)
        block.bind(item.title, item.logoUrl, metaChips(item, details), tags(details), item.overview)
        actions.bind(item)
    }

    /** The genres and the studio, as the chips under the logo. */
    private fun tags(details: Details?): List<Chip> =
        details?.genres.orEmpty().map { Chip.Outline(it) } + listOfNotNull(details?.studio?.let { Chip.Text(it) })

    private fun metaChips(item: MediaItem, details: Details?): List<Chip> = buildList {
        val show = item.kind == MediaItem.Kind.SERIES
        add(kindChip(context, show))
        item.year?.let { add(yearChip(it, show, details?.continuing == true, details?.endYear)) }
        if (show) {
            addAll(showCountChips(context, details?.seasonCount, details?.episodeCount))
        } else {
            item.runtimeMinutes?.takeIf { it > 0 }?.let { add(Chip.Text(MediaItem.duration(it))) }
        }
        item.officialRating?.let { add(Chip.Text(it)) }
        item.score()?.let { add(Chip.Score(it)) }
        (if (show) showMedia else item.media)?.chips()?.forEach { add(Chip.Outline(it)) }
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = launchLoading {
            val details = async { session.details(start.id) }
            val seasons = async { if (start.kind == MediaItem.Kind.SERIES) session.seasons(start.id) else emptyList() }
            val next = async { if (start.kind == MediaItem.Kind.SERIES) runCatching { session.nextEpisode(start.id) }.getOrNull() else null }
            val similar = async { runCatching { session.similar(start.id) }.getOrDefault(emptyList()) }
            // A failed extras read leaves the rest of the page intact, like similar and the trailer
            val extras = async { runCatching { session.extras(start.id) }.getOrDefault(emptyList()) }
            val trailerList = async { runCatching { session.trailers(start.id) }.getOrDefault(emptyList()) }
            val d = details.await()
            showItem(d.item, d)
            episodeCount = d.episodeCount
            playabilityLoaded = true
            actions.next = next.await()
            actions.bind(d.item)
            updatePlayability()
            // The files the play target is held as decide whether the bar offers a version choice
            (if (start.kind == MediaItem.Kind.SERIES) actions.next else d.item)?.let(::loadVersions)
            // A title without one keeps the button hidden rather than opening an empty page
            trailer = chooseTrailer(trailerList.await())
            actions.showTrailer(trailer != null)
            loadWatchlist(d)
            backdrop.show(backdropRequest(d.item.backdropUrl))
            addRows(d, seasons.await(), similar.await(), extras.await())
            // Every episode's streams are the heaviest read, so they wait for the page: their chips join the meta line after
            if (start.kind != MediaItem.Kind.SERIES) return@launchLoading
            showMedia = runCatching { session.showMedia(start.id) }.getOrNull() ?: return@launchLoading
            block.setMeta(metaChips(d.item, d))
        }
    }

    /**
     * Offers Play, "Play all" and "Shuffle" exactly when there is something to play: a film
     * always (itself), a show's Play only with an episode to start at, its queue pills once a
     * read says the show has episodes (the queue plays them all, from wherever it resumes),
     * a collection through its titles. Until the first read lands a show's pills stay hidden,
     * so focus never rests on a Play that has no episode to start.
     */
    private fun updatePlayability() {
        val playable = detailsPlayable(item.kind, episodeCount, actions.next != null)
        val queueable = detailsQueueable(item.kind, episodeCount, playabilityLoaded)
        actions.showQueueActions(queueable, queueable)
        actions.showPlay(playable)
    }

    /**
     * "Play all" / "Shuffle": fetches the list behind this page whole (a show's episodes, a
     * collection's titles), then opens the player on it — in order from the resume point, or
     * shuffled from a random title. The player walks the queue from there.
     */
    private fun playQueue(shuffled: Boolean) {
        if (queueBusy) return
        queueBusy = true
        val current = item
        scope.launch {
            try {
                val service = PlaybackService(context, session)
                val (items, startId) = if (current.kind == MediaItem.Kind.SERIES) {
                    service.seriesQueueItems(current.id)
                } else {
                    service.expandPlayable(listOf(current)) to null
                }
                val bundle = buildPlayQueue(items, shuffled, startId = if (shuffled) null else startId)
                // An empty queue is nothing to play, not a broken page: the pills are hidden
                // then, so a press that still lands here stays silent
                if (bundle != null) {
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

    /**
     * The versions of [target] — the item Play starts: a movie itself, a show's next episode —
     * shown as the bar's "Version" pill when there is more than one. Asked off the page's main
     * load, like the show's media chips, and dropped when the play target has moved on since.
     * A failed read simply leaves the pill hidden: Play still plays the default version.
     */
    private fun loadVersions(target: MediaItem) {
        versionsJob?.cancel()
        versionsJob = scope.launch {
            val found = try {
                PlaybackService(context, session).sources(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The read failed: if the play target has moved on since, the pill may still be
                // showing the previous target's choice — hide it rather than offer that stale one
                val current = if (item.kind == MediaItem.Kind.SERIES) actions.next else item
                if (current?.id != target.id) actions.showVersions(null, emptyList())
                return@launch
            }
            val current = if (item.kind == MediaItem.Kind.SERIES) actions.next else item
            if (current?.id != target.id) return@launch
            val withVersions = current.copy(versions = found)
            if (item.kind == MediaItem.Kind.SERIES) actions.next = withVersions else item = withVersions
            actions.showVersions(withVersions, found)
        }
    }

    private fun rawkoon() = (app.profiles.get(session.profile.id) ?: session.profile).rawkoonDiscover(context)

    private var tmdbId: Int? = null

    /**
     * The button needs a Rawkoon session and the title's TMDB id. The state is one read of the
     * watchlist, lighter than the title modal (which pulls TMDB's details and credits) for one flag.
     */
    private fun loadWatchlist(d: Details) {
        tmdbId = d.tmdbId
        val id = d.tmdbId ?: return
        val api = rawkoon() ?: return
        scope.launch {
            val list = runCatching { api.watchlist() }.getOrNull() ?: return@launch
            inList = list.any { it.tmdbId == id && it.isMovie == (start.kind != MediaItem.Kind.SERIES) }
            actions.showWatchlist(inList)
        }
    }

    /** Flips at once and goes back, with a message, if Rawkoon refuses. */
    private fun toggleWatchlist() {
        val id = tmdbId ?: return
        val api = rawkoon() ?: return
        if (listBusy) return
        val wanted = inList != true
        val isMovie = item.kind != MediaItem.Kind.SERIES
        inList = wanted
        actions.showWatchlist(wanted)
        listBusy = true
        // Set before the call: leaving the page cancels it after the server may already have the change
        RawkoonHome.watchlistChanged = true
        scope.launch {
            try {
                if (wanted) api.addToWatchlist(isMovie, id, item.title, null, item.overview.ifEmpty { null }, item.year, item.communityRating?.toDouble())
                else api.removeFromWatchlist(isMovie, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                inList = !wanted
                actions.showWatchlist(inList)
                Toast.makeText(context, R.string.action_failed, Toast.LENGTH_SHORT).show()
            } finally {
                listBusy = false
            }
        }
    }

    private fun addRows(details: Details, seasons: List<MediaItem>, similar: List<MediaItem>, extras: List<MediaItem>) {
        if (seasons.isNotEmpty()) {
            val section = Section(context, "seasons", string(R.string.row_seasons, seasons.size))
            section.row.setCards(
                seasons.map { s ->
                    val count = s.childCount?.let { context.resources.getQuantityString(R.plurals.episodes_count, it, it) }
                    Card(context, s, false, app.images, {}, { openItem(it.item) }, caption = s.title to count).withMenu()
                },
            )
            addSection(section)
        }
        if (details.people.isNotEmpty()) {
            val section = Section(context, "cast", string(R.string.row_cast))
            section.row.setCards(details.people.map { p -> PersonCard(context, p, app.images).apply { setOnClickListener { activity.push(PersonScreen(activity, session, p, byId = true, active)) } } })
            addSection(section)
        }
        // An extra is played, not opened: it is a short item of its own, so OK starts it in the
        // player, which reports its progress like any other item's
        if (extras.isNotEmpty()) {
            val section = Section(context, "extras", string(R.string.row_extras))
            section.row.setCards(
                extras.map { e ->
                    Card(context, e, true, app.images, {}, { activity.push(PlayerScreen(activity, session, it.item)) }, caption = e.title to e.runtimeMinutes?.let { MediaItem.duration(it) })
                },
            )
            addSection(section)
        }
        if (similar.isNotEmpty()) {
            val section = Section(context, "similar", string(R.string.row_similar))
            section.row.setCards(similar.map { s -> Card(context, s, false, app.images, {}, { openItem(it.item) }).withMenu() })
            addSection(section)
        }
    }

    private fun addSection(section: Section) {
        section.row.onLeftEdge = { rail.activeItem() }
        page.column.addView(section)
        // Only the first row peeks in under the title block
        if (page.column.childCount == 2 && isFullyShown) section.row.arrive()
    }

    override fun focusDefault() {
        actions.focusEntry()
    }

    /** Back from the player: the progress and the episode to play next have changed. */
    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (!first) refresh()
    }

    override val livePage get() = LivePage.DETAILS

    override fun onLive(kinds: Set<LiveKind>) = refresh()

    /**
     * Reads the title again for the progress, the checks and the episode to play next; the rows
     * under it stay. The three steps stand on their own: a failed next-episode read keeps the
     * details just read and the episode the page already had, rather than dropping both.
     */
    private fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            app.awaitStop()
            val d = try {
                session.details(start.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            item = d.item
            episodeCount = d.episodeCount
            playabilityLoaded = true
            actions.bind(d.item)
            if (start.kind != MediaItem.Kind.SERIES) {
                actions.next = null
                updatePlayability()
                loadVersions(d.item)
                return@launch
            }
            val previous = actions.next
            actions.next = try {
                session.nextEpisode(start.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The episode the page had is still the best guess; the next refresh asks again
                actions.next
            }
            // A different next episode (or none) makes the pill's choice stale: hide it until the
            // new target's versions are read, rather than offer the previous episode's files
            if (actions.next?.id != previous?.id) actions.showVersions(null, emptyList())
            updatePlayability()
            actions.next?.let(::loadVersions)
        }
    }
}

/**
 * Whether a details page has anything to play, and so may offer Play: a film (and anything
 * that is not a show) plays itself, while a show needs an episode to start at — the resume
 * point [hasNextEpisode] — and a count that does not say there are none. A show watched to
 * its end still has a next episode (its first, to start over), so this stays true for it;
 * only a show with no episodes in the library, or one whose next episode is not known yet,
 * offers no Play.
 */
internal fun detailsPlayable(kind: MediaItem.Kind, episodeCount: Int?, hasNextEpisode: Boolean): Boolean = when (kind) {
    MediaItem.Kind.SERIES -> episodeCount != 0 && hasNextEpisode
    else -> true
}

/**
 * Whether a details page may offer "Play all" / "Shuffle": a collection always (its titles),
 * a show once a read has landed and does not say it has no episodes. Unlike Play (see
 * [detailsPlayable]) the queue does not need a next episode to start at — it plays the
 * episode list itself — so a show whose resume-point read comes back empty (an empty first
 * season, a transient failure) keeps its queue pills. Until the first read lands a null
 * [episodeCount] is unknown rather than omitted, so a show offers no queue yet.
 */
internal fun detailsQueueable(kind: MediaItem.Kind, episodeCount: Int?, loaded: Boolean): Boolean = when (kind) {
    MediaItem.Kind.SERIES -> loaded && episodeCount != 0
    MediaItem.Kind.OTHER -> true
    else -> false
}
