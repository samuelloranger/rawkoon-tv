package cloud.rawkoon.tv.screens

import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.FindGroup
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.favorites
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.playback.buildPlayQueue
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The profile's favorites as rows, like home: films, shows, episodes, collections. It reloads
 * whenever it comes back to the top, since a title is usually unfavorited on its own page, and
 * the rows are updated in place so focus stays where it was. "Play all" / "Shuffle" over the
 * rows queue the favorites whole — each show as the episode it resumes at.
 */
class FavoritesScreen(activity: MainActivity, session: JellyfinSession) :
    RowsPage(activity, session, Destination.FAVORITES, headerTop = Tokens.PAGE_HEADER_TOP, rowsTop = Tokens.PAGE_ROWS_TOP + QUEUE_BAR_H, queueBarHeight = QUEUE_BAR_H) {
    // Declared before init: a property set after load() starts would reset the running job to null
    private var loading: Job? = null

    /** The favorites on screen, in row order: what "Play all" queues. */
    private var found: Map<FindGroup, List<MediaItem>> = emptyMap()
    private var queueBusy = false

    init {
        load()
    }

    private fun load() {
        loading?.cancel()
        loading = scope.launch {
            try {
                app.awaitStop()
                found = session.favorites()
                if (found.isEmpty()) showEmpty(string(R.string.favorites_empty)) else {
                    show(rowsFor(found))
                    showQueueActions(onPlayAll = { playFavorites(shuffled = false) }, onShuffle = { playFavorites(shuffled = true) })
                }
            } catch (e: Exception) {
                fail(e, R.string.favorites_error, retry = ::load, takeFocus = true, silentIfRows = true)
            }
        }
    }

    /** Every favorite as the player can play it (a show as its resume episode), in row order, then the queue. */
    private fun playFavorites(shuffled: Boolean) {
        if (queueBusy) return
        queueBusy = true
        val groups = found
        scope.launch {
            try {
                val items = PlaybackService(context, session).expandPlayable(groups.values.flatten())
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

    /** With no rows yet, [show] puts focus on the first card as soon as they arrive. */
    override val isRailPage get() = true

    override fun focusDefault() {
        firstFocus()?.requestFocus()
    }

    override val livePage get() = LivePage.FAVORITES

    override fun onLive(kinds: Set<LiveKind>) = load()

    /** Coming back from a title's page: refresh in place, keeping focus. */
    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (!first) load()
    }

    private companion object {
        /** Room the queue bar takes above the rows, whose top shifts down by it. */
        const val QUEUE_BAR_H = 52
    }
}
