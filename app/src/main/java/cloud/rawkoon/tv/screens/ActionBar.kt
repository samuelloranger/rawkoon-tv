package cloud.rawkoon.tv.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.MediaVersion
import cloud.rawkoon.tv.jellyfin.Trailer
import cloud.rawkoon.tv.ui.CircleButton
import cloud.rawkoon.tv.ui.EntryRow
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The actions under a title: play or resume (the player comes in the next milestone), watched,
 * favorite and, when the page can reach Rawkoon, "My list". The toggles change on screen at once, [onChanged] included, and go back if the server
 * refuses. "…" opens the card menu's other actions for the same item.
 */
class ActionBar(private val screen: RailScreen) {
    private val context = screen.context
    val primary = PillButton(context, context.getString(R.string.play), Icon.PLAY, primary = true, height = 40)

    /** Runs before the bar is used or gets focus: a page that settles its item late catches up first. */
    var beforeUse: () -> Unit = {}

    /** Coming from above or below, focus lands on the main action rather than the nearest button. */
    val view: LinearLayout = object : EntryRow(context) {
        override fun entry(): View = entryTarget()

        override fun requestChildFocus(child: View?, focused: View?) {
            if (!hasFocus()) beforeUse()
            super.requestChildFocus(child, focused)
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }.noClip()
    /** "Play all": the whole list behind this page, in order. Shown by [showQueueActions]. */
    val playAll = PillButton(context, context.getString(R.string.play_all), Icon.EPISODES, height = 40).apply { visibility = View.GONE }

    /** "Shuffle": the same list, shuffled. Shown by [showQueueActions]. */
    val shuffle = PillButton(context, context.getString(R.string.shuffle), Icon.SHUFFLE, height = 40).apply { visibility = View.GONE }

    /** "Version": which file of the title to play, when it is held as more than one. Shown by [showVersions]. */
    val version = PillButton(context, context.getString(R.string.media_version), Icon.LAYERS, height = 40).apply { visibility = View.GONE }

    /** The item the version pill plays, and the files it may choose between; null when there is no choice. */
    private var versionTarget: MediaItem? = null
    private var versionOptions: List<MediaVersion> = emptyList()

    private val watched = CircleButton(context, Icon.CHECK, context.getString(R.string.watched))
    private val favorite = CircleButton(context, Icon.HEART, context.getString(R.string.favorite))
    private val trailer = CircleButton(context, Icon.FILM, context.getString(R.string.title_trailer)).apply { visibility = View.GONE }
    private val watchlist = CircleButton(context, Icon.PLUS, context.getString(R.string.rk_watchlist_add)).apply { visibility = View.GONE }

    /** The card menu's other actions (start over, artwork, the show); hidden when the bar's buttons cover them all. */
    private val more = CircleButton(context, Icon.ELLIPSIS, context.getString(R.string.more_actions)).apply { visibility = View.GONE }
    private var item: MediaItem? = null

    /** The "My list" button was pressed; the page owns the Rawkoon call. */
    var onWatchlist: () -> Unit = {}

    /** The trailer button was pressed; the page plays the trailer it read. */
    var onTrailer: () -> Unit = {}

    /** "Play all" was pressed; the page builds the queue for its list and opens the player on it. */
    var onPlayAll: () -> Unit = {}

    /** "Shuffle" was pressed; the page builds a shuffled queue for its list and opens the player on it. */
    var onShuffle: () -> Unit = {}

    /** For a show: the episode the play button resumes or starts. */
    var next: MediaItem? = null

    /**
     * A toggle changed item [id] on screen, or put it back after a refusal: a page showing it
     * elsewhere (its card) applies [change] to its own copy, which a refresh may have made newer.
     */
    var onChanged: (id: String, change: (MediaItem) -> MediaItem) -> Unit = { _, _ -> }

    init {
        view.addView(primary)
        view.addView(version, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(6) })
        view.addView(playAll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(6) })
        view.addView(shuffle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(2) })
        view.addView(trailer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(6) })
        view.addView(watched, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(6) })
        view.addView(favorite, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(2) })
        view.addView(watchlist, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(2) })
        view.addView(more, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(2) })
        primary.setOnClickListener { play() }
        version.setOnClickListener {
            beforeUse()
            val target = versionTarget ?: return@setOnClickListener
            screen.cardMenus.openVersions(target, versionOptions)
        }
        playAll.setOnClickListener { beforeUse(); onPlayAll() }
        shuffle.setOnClickListener { beforeUse(); onShuffle() }
        trailer.setOnClickListener { onTrailer() }
        watched.setOnClickListener { toggle(watched = true) }
        favorite.setOnClickListener { toggle(watched = false) }
        watchlist.setOnClickListener { onWatchlist() }
        more.setOnClickListener { openMore() }
        // Artwork actions wait on the account's policy: the button shows once it is known
        screen.scope.launch {
            screen.session.loadCanEditArt()
            item?.let(::showMore)
        }
    }

    /** Where entering the bar lands: Play when it's shown, else Watched, the first action that remains. */
    // Visibility, not isShown: a page opened by a launcher card focuses before the window is attached,
    // when nothing counts as shown yet
    private fun entryTarget(): View = if (primary.visibility == View.VISIBLE) primary else watched

    /** Focuses [entryTarget]: a page whose Play is hidden must not land focus on it. */
    fun focusEntry() {
        entryTarget().requestFocus()
    }

    fun bind(item: MediaItem) {
        this.item = item
        primary.label.text = playLabel(item)
        watched.setOn(item.played)
        favorite.setOn(item.favorite)
        // The pill's choice belongs to its target: a movie's own id, or — for a show, whose item
        // is the show — the next episode's. Anything else is a stale choice from another title
        // (or another episode), and Play would no longer start what the pill offers.
        val target = versionTarget
        val expected = if (item.kind == MediaItem.Kind.SERIES) next?.id else item.id
        if (target != null && target.id != expected) {
            showVersions(null, emptyList())
        }
        showMore(item)
    }

    private fun showMore(item: MediaItem) {
        val show = screen.cardMenus.offers(item, BAR_ACTIONS)
        // A hidden focused button would hand focus to whatever Android finds first: the main action takes it
        if (!show && more.hasFocus()) entryTarget().requestFocus()
        more.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** The menu beside "…": the bar's item, and a change from it reaches the page like the bar's own toggles. */
    private fun openMore() {
        beforeUse()
        val current = item ?: return
        screen.cardMenus.openFor(more, current, BAR_ACTIONS) { id, change ->
            item?.takeIf { it.id == id }?.let { bind(change(it)) }
            onChanged(id, change)
        }
    }

    /** Shows the "My list" button, lit when the title is in the list; [inList] null hides it (no Rawkoon, or no TMDB id). */
    fun showWatchlist(inList: Boolean?) {
        watchlist.visibility = if (inList == null) View.GONE else View.VISIBLE
        watchlist.setOn(inList == true)
        watchlist.contentDescription = context.getString(if (inList == true) R.string.rk_watchlist_in else R.string.rk_watchlist_add)
    }

    /** Shows the trailer button only for a title the server has one for. */
    fun showTrailer(has: Boolean) {
        if (!has && trailer.hasFocus()) entryTarget().requestFocus()
        trailer.visibility = if (has) View.VISIBLE else View.GONE
    }

    /**
     * Shows the "Version" pill when [target] (the item Play would start: the movie itself, or
     * a show's next episode) is held as more than one file, [versions] being those files. A
     * hidden focused pill hands focus to the main action, like the other toggles here.
     */
    fun showVersions(target: MediaItem?, versions: List<MediaVersion>) {
        versionTarget = target?.takeIf { versions.size > 1 }
        versionOptions = if (versionTarget == null) emptyList() else versions
        if (versionTarget == null && version.hasFocus()) entryTarget().requestFocus()
        version.visibility = if (versionTarget == null) View.GONE else View.VISIBLE
    }

    /**
     * Shows or hides the Play pill: a page whose title has nothing to play (a show with no
     * episodes in the library) offers no Play at all, rather than a button that can only fail.
     * Hiding it takes any version choice with it, and a hidden focused pill hands focus to
     * Watched, like the other toggles here.
     */
    fun showPlay(show: Boolean) {
        val wasShown = primary.visibility == View.VISIBLE
        if (!show) {
            showVersions(null, emptyList())
            if (primary.hasFocus()) watched.requestFocus()
        }
        primary.visibility = if (show) View.VISIBLE else View.GONE
        // Play appearing after the bar was entered on the fallback (it was hidden while the
        // page loaded) takes the focus it would have had from the start — unless the viewer
        // has since moved on to another button
        if (show && !wasShown && watched.hasFocus()) primary.requestFocus()
    }

    /**
     * Shows the "Play all" and "Shuffle" pills when the page behind the bar has a list to play
     * through (a show's episodes, a season's). A hidden focused pill hands focus to the main
     * action, like the other toggles here.
     */
    fun showQueueActions(playAll: Boolean, shuffle: Boolean) {
        if (!playAll && this.playAll.hasFocus()) entryTarget().requestFocus()
        if (!shuffle && this.shuffle.hasFocus()) entryTarget().requestFocus()
        this.playAll.visibility = if (playAll) View.VISIBLE else View.GONE
        this.shuffle.visibility = if (shuffle) View.VISIBLE else View.GONE
    }

    /** Plays the item, or for a show the episode it is at. */
    private fun play() {
        beforeUse()
        val current = item ?: return
        val target = if (current.kind == MediaItem.Kind.SERIES) next else current
        // Nothing to play (a show with no episodes): the pill is hidden then, so a press that
        // still lands here stays silent rather than reporting the page as broken
        if (target == null) return
        screen.activity.push(PlayerScreen(screen.activity, screen.session, target))
    }

    private fun playLabel(item: MediaItem): String {
        val episode = next?.takeIf { item.kind == MediaItem.Kind.SERIES } ?: item.takeIf { it.kind == MediaItem.Kind.EPISODE }
        val started = (episode ?: item).progress != null
        val label = episode?.episodeLabel
        return when {
            label != null -> context.getString(if (started) R.string.resume_episode else R.string.play_episode, label)
            started -> context.getString(R.string.resume)
            else -> context.getString(R.string.play)
        }
    }

    private fun toggle(watched: Boolean) {
        beforeUse()
        val current = item ?: return
        // Marking watched clears the resume point on the server: the page shows it at once, "Play" included
        fun change(now: MediaItem) = when {
            !watched -> now.copy(favorite = !current.favorite)
            current.played -> now.copy(played = false)
            else -> now.copy(played = true, progress = null, resumeMs = 0)
        }
        val updated = change(current)
        bind(updated)
        onChanged(current.id, ::change)
        screen.scope.launch {
            try {
                if (watched) screen.session.setPlayed(current.id, updated.played) else screen.session.setFavorite(current.id, updated.favorite)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Put back only this field: another toggle may have changed the item meanwhile
                fun restore(now: MediaItem) =
                    if (watched) now.copy(played = current.played, progress = current.progress, resumeMs = current.resumeMs) else now.copy(favorite = current.favorite)
                item?.takeIf { it.id == current.id }?.let { bind(restore(it)) }
                // The item's card goes back too, even once the bar has moved on to another item
                onChanged(current.id, ::restore)
                Toast.makeText(context, R.string.action_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal companion object {
        /** What the bar's own buttons do: play or resume, the version pill, watched, favorite and "My list". */
        val BAR_ACTIONS = setOf(
            CardAction.PLAY, CardAction.RESUME, CardAction.PLAY_VERSION, CardAction.MARK_WATCHED, CardAction.MARK_UNWATCHED,
            CardAction.ADD_FAVORITE, CardAction.REMOVE_FAVORITE, CardAction.ADD_TO_LIST, CardAction.REMOVE_FROM_LIST,
        )
    }
}

/**
 * Plays or opens [trailer]: a local file in the app's player, a remote URL in whatever app takes
 * it. An Android TV usually has no browser, so the missing app gets a message rather than a crash.
 */
internal fun openTrailer(activity: MainActivity, session: JellyfinSession, trailer: Trailer) {
    trailer.local?.let {
        // A trailer with an item of its own reports like any other playback; one held as a media
        // source of its feature reports nothing, or its positions would land on the feature
        activity.push(
            PlayerScreen(
                activity, session, it,
                initialMediaSourceId = trailer.mediaSourceId,
                reportProgress = trailer.mediaSourceId == null,
            ),
        )
        return
    }
    val url = trailer.url ?: return
    try {
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(activity, R.string.title_trailer_no_app, Toast.LENGTH_SHORT).show()
    }
}
