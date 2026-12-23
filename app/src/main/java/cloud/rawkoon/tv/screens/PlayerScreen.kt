package cloud.rawkoon.tv.screens

import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.jellyfin.Chapter
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.nextChapterStart
import cloud.rawkoon.tv.jellyfin.previousChapterStart
import cloud.rawkoon.tv.jellyfin.unhideSeries
import cloud.rawkoon.tv.live.RemoteCommand
import cloud.rawkoon.tv.playback.PlayQueue
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.playback.RememberedTracks
import cloud.rawkoon.tv.playback.Stream
import cloud.rawkoon.tv.playback.TrackMemory
import cloud.rawkoon.tv.playback.TrickplayLoader
import cloud.rawkoon.tv.playback.VideoPlayer
import cloud.rawkoon.tv.screens.player.AutoplayTracker
import cloud.rawkoon.tv.screens.player.ChapterPanel
import cloud.rawkoon.tv.screens.player.DisplayMatcher
import cloud.rawkoon.tv.screens.player.EpisodePanel
import cloud.rawkoon.tv.screens.player.PlayerChrome
import cloud.rawkoon.tv.screens.player.PlayerSettings
import cloud.rawkoon.tv.screens.player.ProgressReporter
import cloud.rawkoon.tv.screens.player.ScrubController
import cloud.rawkoon.tv.screens.player.SegmentSkipper
import cloud.rawkoon.tv.screens.player.TrackMenus
import cloud.rawkoon.tv.screens.player.MAX_NETWORK_RETRIES
import cloud.rawkoon.tv.screens.player.NETWORK_RETRY_DELAY_MS
import cloud.rawkoon.tv.screens.player.advanceStopPosition
import cloud.rawkoon.tv.screens.player.endStopPosition
import cloud.rawkoon.tv.screens.player.isNetworkError
import cloud.rawkoon.tv.screens.player.seekTarget
import cloud.rawkoon.tv.screens.player.togglePlayback
import cloud.rawkoon.tv.screens.player.isEpisode
import cloud.rawkoon.tv.syncplay.SyncPlayAction
import cloud.rawkoon.tv.syncplay.SyncPlayController
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.fill
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.GeneralCommand
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.PlaystateRequest
import org.jellyfin.sdk.model.api.SendCommandType

/**
 * The player: the video full screen, and over it, while shown, the title, the seek bar with
 * trickplay thumbnails and the controls. With the controls hidden, Left and Right seek, OK pauses
 * (or skips the intro when the skip button is up), and Back stops. Progress goes back to Jellyfin
 * as it plays, so "Continue watching" picks up where you left. The pieces live in
 * [cloud.rawkoon.tv.screens.player]; this screen loads the stream, listens to ExoPlayer and
 * handles the keys.
 *
 * Given a [queue] (with its items in [queueItems]), the player walks it: the next button, the
 * media-next key, the up-next countdown and "Still watching?" all move along the queue, which
 * was fetched whole before this screen opened, so playing on asks the server for nothing but
 * the next item's stream. Without one, a single episode still plays its show's next episode,
 * asked for as before.
 */
@OptIn(UnstableApi::class)
class PlayerScreen(
    activity: MainActivity,
    private val session: JellyfinSession,
    private var item: MediaItem,
    private val initialStartMs: Long? = null,
    private val initialAudioIndex: Int? = null,
    private val initialSubtitleIndex: Int? = null,
    private val initialMediaSourceId: String? = null,
    /**
     * Whether this playback is the item's own, to be reported and furnished with its chapters
     * and segments. False when the item is a trailer held as one of its own media sources: the
     * stream belongs to the feature, so reporting it — or fetching the feature's marks to lay
     * over the trailer file — would write the trailer's positions onto the feature.
     */
    private val reportProgress: Boolean = true,
    queue: PlayQueue? = null,
    private val queueItems: Map<String, MediaItem> = emptyMap(),
) : Screen(activity) {
    /** The list being played through, when the screen opened on one; dropped if playback leaves it. */
    private var queue: PlayQueue? = queue
    override val view = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        // Park focus here while the controls are hidden, rather than on an invisible button.
        isFocusable = true
    }
    override val slides get() = false

    /** The player shows a profile's session too: another app may pause, seek or stop it. */
    override val remoteSession: JellyfinSession get() = session
    private val service = PlaybackService(context, session)
    private val settings = PlayerSettings.read(context, session.profile.id)
    private val player = VideoPlayer(context, service.authorization, service.serverUrl, settings.skipBackMs, settings.skipForwardMs, Prefs.assDirectPlay(context))
    private val autoplay = AutoplayTracker(settings.stillWatchingAfter)
    private val displayMatcher = DisplayMatcher(activity, player.exo, mainHandler, settings.matchDisplay)
    private val trickplayLoader = TrickplayLoader(context, service.authorization)
    private val trackMemory = TrackMemory(context, session.profile.id)

    private val surface = PlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        keepScreenOn = true
        setShutterBackgroundColor(Color.BLACK)
        subtitleView?.apply {
            val style = settings.subtitleStyle
            setStyle(CaptionStyleCompat(style.textColor, style.backgroundColor, Color.TRANSPARENT, style.edgeType, style.edgeColor, Fonts.medium(context)))
            setFractionalTextSize(style.textSizeFraction)
            setBottomPaddingFraction(0.08f)
        }
    }

    init {
        // The preview clip's decoder would compete with the video's
        app.clips.release()
        surface.player = player.exo
        player.attachAss(surface.subtitleView)
        view.addView(surface, fill())
    }

    private var next: MediaItem? = null
    private var triedTranscode = false
    private var networkRetries = 0
    private val retryPrepare = Runnable { player.exo.prepare() }
    private var loadJob: Job? = null

    /** The next episode's stream, asked for before the switch, and what it was asked with. */
    private data class Prefetched(val itemId: String, val startMs: Long, val remembered: RememberedTracks?, val maxBitrateMbps: Int, val stream: Stream)
    private var prefetched: Prefetched? = null
    private var prefetchJob: Job? = null
    private val prefetchCheck = Runnable { prefetchNext() }

    /** Where the stream loading now was asked to start. */
    private var startMs = 0L

    /**
     * The group item a PlayItem fetch is loading, until its stream is the loaded one: while it
     * is set and different, Ready/Buffering reports are suppressed, so the old item rebuffering
     * during the fetch cannot report the new playlist item against its own position.
     */
    private var pendingGroupItemId: String? = null

    /**
     * Whether the start now playing reports: the screen's flag until a start names its own
     * decision, then that decision — so a restart (track, quality, transcode) of an item named
     * over a silent screen keeps reporting, and a source trailer's restarts stay silent.
     */
    private var currentReported: Boolean = reportProgress

    private val tick = Runnable {
        updateProgress()
        scheduleTick()
    }
    private val chrome: PlayerChrome = PlayerChrome(
        context, app, view, surface, mainHandler,
        isPlaying = { player.exo.isPlaying },
        dialogOpen = { menus.isOpen },
        onShow = { updateProgress() },
        onSettled = { scheduleTick() },
        skipBackSeconds = (settings.skipBackMs / 1000).toInt(),
        skipForwardSeconds = (settings.skipForwardMs / 1000).toInt(),
    )
    private val reporter = ProgressReporter(service, player.exo, mainHandler, scope, app)
    private val scrub = ScrubController(
        context, chrome, player.exo, trickplayLoader, mainHandler,
        refresh = { updateProgress() },
        onSeek = { position -> if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, position) },
    )
    private val skipper = SegmentSkipper(
        context, chrome, player.exo, mainHandler, settings,
        hasNext = { peekNextItem() != null },
        playNext = { auto -> playNext(auto) },
        plan = { autoplay.plan(settings.autoplayNext, settings.countdownSeconds) },
        nextIsEpisode = { peekNextItem()?.isEpisode ?: item.isEpisode },
        onSeek = { position -> if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, position) },
    )
    private val menus: TrackMenus = TrackMenus(context, view, chrome, player, reporter, trackMemory, series = { item.seriesId.takeIf { item.isEpisode } }) { position, audio, subtitleIndex, previous ->
        // A file that already failed to play directly stays transcoded, whatever the new tracks or quality;
        // the restart keeps this TV's play state, so a group pause survives a track change
        start(item, position, audio, subtitleIndex, previous.mediaSourceId, direct = !triedTranscode || previous.method == PlayMethod.DIRECT_PLAY, autoplay = player.exo.playWhenReady)
    }

    private val episodePanel = EpisodePanel(
        context, app, session, scope, mainHandler, view,
        play = { target -> playEpisode(target) },
        onClosed = {
            chrome.held = false
            chrome.setChrome(true)
        },
    )
    private val chapterPanel = ChapterPanel(
        context, view,
        seek = { position ->
            player.exo.seekTo(position)
            if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, position)
            updateProgress()
            chrome.scheduleHide()
        },
        onClosed = {
            chrome.held = false
            chrome.setChrome(true)
        },
    )

    /** The item's chapters, once Jellyfin has said whether it has any. */
    private var chapters: List<Chapter> = emptyList()

    init {
        chrome.episodesButton.setOnClickListener { openEpisodes() }
        chrome.chaptersButton.setOnClickListener { openChapters() }
        chrome.rewind.setOnClickListener { seekBy(-settings.skipBackMs) }
        chrome.forward.setOnClickListener { seekBy(settings.skipForwardMs) }
        chrome.playPause.setOnClickListener { togglePause() }
        chrome.nextButton.setOnClickListener { playNext(auto = false) }
        chrome.syncPlayButton.setOnClickListener {
            chrome.setChrome(false)
            activity.push(SyncPlayScreen(activity, session))
        }
        app.syncPlay.bind("${session.profile.id}:${session.userId}")
        updateWatchingIndicator()
        scheduleSyncPlayPing()
    }

    // --- Loading -------------------------------------------------------------------------------

    private fun start(
        target: MediaItem,
        startMs: Long,
        audio: Int? = null,
        subtitleIndex: Int? = null,
        mediaSourceId: String? = null,
        direct: Boolean = true,
        reported: Boolean? = null,
        autoplay: Boolean = true,
    ) {
        // A start that didn't say inherits the last start's decision (the screen's flag on the
        // first start); one that named its item reports as that item's own playback
        val reporting = playbackReported(reported, currentReported)
        currentReported = reporting
        alignQueue(target)
        item = target
        // A start for anything but the pending group item supersedes its fetch: stop suppressing
        // Ready for it (the fetch's own stale guard drops its result when it lands)
        if (pendingGroupItemId != null && pendingGroupItemId != target.id) pendingGroupItemId = null
        // The group's current item before this start claims it: a different title started in a
        // group becomes the group's item below, instead of playing solo against the old one
        val groupItemBeforeStart = app.syncPlay.currentItemId
        val targetId = runCatching { JellyfinSession.parseId(target.id) }.getOrNull()
        targetId?.let(app.syncPlay::onLocalItemStarted)
        networkRetries = 0
        mainHandler.removeCallbacks(retryPrepare)
        this.startMs = startMs
        if (reporting) app.lastPlayed = target
        reporter.reset()
        reporter.enabled = reporting
        chrome.resetProgress()
        chrome.showTitle(target) { item === target }
        skipper.hide()
        displayMatcher.reset()
        chrome.showSpinner(true)
        loadJob?.cancel()
        prefetchJob?.cancel()
        prefetchJob = null
        mainHandler.removeCallbacks(prefetchCheck)
        loadJob = scope.launch {
            try {
                // A new episode, rather than the same one again with other tracks, gets the show's last picks
                val remembered = if (audio == null && subtitleIndex == null && target.isEpisode) target.seriesId?.let(trackMemory::read) else null
                // The next episode asked for ahead serves when nothing it was asked with has changed since
                val ready = prefetched?.takeIf { it == Prefetched(target.id, startMs, remembered, menus.maxBitrateMbps, it.stream) && audio == null && subtitleIndex == null && mediaSourceId == null && direct }
                prefetched = null
                val s = ready?.stream ?: service.stream(target, startMs, audio, subtitleIndex, mediaSourceId, direct = direct, remembered = remembered, maxBitrateMbps = menus.maxBitrateMbps, preferredAudio = settings.audioLanguage)
                reporter.stream = s
                // The pending group item is now the loaded stream: its coming STATE_READY may
                // report Ready (the suppression covered only the fetch window above)
                if (target.id == pendingGroupItemId) pendingGroupItemId = null
                player.load(s, startMs)
                // A group item that is not playing yet (everyone buffering, or paused) waits here instead of starting alone
                if (!autoplay) player.exo.pause()
                // Playing into a group makes this the group's item when the group has no playlist
                // yet, or when this title is not the group's current item (starting a different
                // title mid-group must move the group, not play solo against its old item);
                // when the group already named this item, its word stands and nothing is sent
                if (app.syncPlay.inGroup && targetId != null && (app.syncPlay.playlist.isEmpty() || groupItemBeforeStart != targetId)) {
                    // The whole local queue from here on, when there is one: a single-item queue
                    // leaves the server nothing to advance to on NextItem. No queue (one title
                    // played alone) stays a single item; the player falls through to a local
                    // switch when the group has no next/previous to broadcast.
                    val localIds = queue?.groupQueueIds()?.mapNotNull { id -> runCatching { JellyfinSession.parseId(id) }.getOrNull() }?.distinct()
                    val queueIds = if (localIds != null && localIds.firstOrNull() == targetId) localIds else listOf(targetId)
                    launch {
                        runCatching {
                            session.syncPlaySetNewQueue(queueIds, 0, SyncPlayController.msToTicks(startMs))
                        }
                    }
                }
                updateWatchingIndicator()
                // There is a next to play: the queue's next item, or (no queue) an episode's show has one coming
                val upcoming = peekNextItem()
                chrome.nextButton.visibility = if (upcoming != null || (queue == null && target.isEpisode)) View.VISIBLE else View.GONE
                chrome.nextButton.contentDescription = context.getString(if (upcoming?.isEpisode ?: (queue == null && target.isEpisode)) R.string.next_episode else R.string.next_title)
                chrome.episodesButton.visibility = if (target.isEpisode && target.seriesId != null) View.VISIBLE else View.GONE
                chrome.chaptersButton.visibility = View.GONE
                // A borrowed file (a source trailer) wears none of the feature's marks
                if (reporting) loadChapters(target) else {
                    chapters = emptyList()
                    chrome.chapterTicks.chapters = emptyList()
                }
                // With a queue the next item is already known; without one an episode's next is asked of the server
                val nextLoad = launch { next = if (queue == null && target.isEpisode) service.nextEpisode(target) else null }
                launch {
                    val segments = if (reporting) service.segments(target.id) else emptyList()
                    // Credits set to skip by themselves need to know whether an episode follows
                    nextLoad.join()
                    skipper.segments = segments
                    // The playhead may already be inside a segment (resuming, a slow server)
                    skipper.update(player.exo.currentPosition)
                    scheduleTick()
                }
                // A borrowed file's trickplay would be the feature's, keyed to another source: none is fetched
                if (reporting) {
                    launch { scrub.trickplay = service.trickplay(target.id, s.mediaSourceId, context.dp(PlayerChrome.THUMB_W)) }
                } else {
                    scrub.trickplay = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
        chrome.setChrome(true)
    }

    /**
     * Jellyfin's "Play on" over this player: the item asked for at a given position (or the
     * item's own resume point), with the tracks it named. Naming the item already playing resumes
     * it rather than restarting what nobody asked to restart.
     */
    fun playRemote(target: MediaItem, startMs: Long?, audio: Int?, subtitle: Int?, mediaSourceId: String?) {
        if (target.id == item.id && startMs == null) {
            displayMatcher.dropAutoResume()
            player.exo.play()
            chrome.setChrome(true)
            return
        }
        episodePanel.close()
        chapterPanel.close()
        menus.close()
        skipper.stopCountdown()
        reporter.stop(player.exo.currentPosition)
        player.exo.pause()
        scrub.reset()
        next = null
        skipper.reset()
        triedTranscode = false
        // The item named over this player is its own playback, whatever this screen opened on
        start(target, startMs ?: settings.startPosition(target.resumeMs), audio, subtitle, mediaSourceId, reported = true)
    }

    /**
     * Fetches [target]'s chapters, after the stream is on its way, and shows the chapters button
     * and the marks on the seek bar when there are any. A late answer for an item no longer
     * playing is dropped.
     */
    private fun loadChapters(target: MediaItem) {
        chapters = emptyList()
        chrome.chapterTicks.chapters = emptyList()
        scope.launch {
            val list = service.chapters(target.id)
            if (item !== target || list == chapters) return@launch
            chapters = list
            chrome.chapterTicks.chapters = list
            chrome.chaptersButton.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            chrome.showSpinner(state == Player.STATE_BUFFERING)
            // While a group PlayItem fetch is in flight the loaded stream is still the old item:
            // its buffering/ready spells must not report the new playlist item the controller
            // already named, at the old item's position
            if (state == Player.STATE_BUFFERING && !groupItemReadySuppressed(pendingGroupItemId, reporter.stream?.itemId)) reportSyncPlayBuffering()
            if (state == Player.STATE_READY && !groupItemReadySuppressed(pendingGroupItemId, reporter.stream?.itemId)) reportSyncPlayReady()
            if (reporter.stream == null) return
            // A file ExoPlayer can't seek in (its index out of reach) would start at the beginning,
            // ignore every seek, and report that as the resume point: the server's stream can seek
            if (state == Player.STATE_READY && !player.exo.isCurrentMediaItemSeekable && !player.exo.isCurrentMediaItemLive && transcodeInstead(startMs)) return
            if (state == Player.STATE_READY) networkRetries = 0
            if (state == Player.STATE_READY && reporter.onReady()) {
                chrome.scheduleHide()
                val hidden = Prefs.nextUpHidden(context, session.profile.id)
                unhideSeries(hidden, item.seriesId).takeIf { it != hidden }?.let { Prefs.setNextUpHidden(context, session.profile.id, it) }
            }
            if (state == Player.STATE_ENDED) ended()
        }

        override fun onTracksChanged(tracks: Tracks) {
            displayMatcher.onTracks(tracks)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Buffering changes isPlaying without changing the user's Play/Pause choice.
            chrome.playPause.setGlyph(if (playWhenReady) Icon.PAUSE else Icon.PLAY)
            if (!playWhenReady) chrome.setChrome(true, autoHide = false) else chrome.scheduleHide()
            if (reporter.started) reporter.progress()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            scheduleTick()
            if (!isPlaying && player.exo.playbackState == Player.STATE_READY) chrome.setChrome(true, autoHide = false) else if (isPlaying) chrome.scheduleHide()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            scheduleTick()
        }

        override fun onPlayerError(error: PlaybackException) {
            // A network blip: prepare again from the same position before blaming the file
            if (isNetworkError(error.errorCode) && networkRetries < MAX_NETWORK_RETRIES) {
                networkRetries++
                chrome.showSpinner(true)
                mainHandler.postDelayed(retryPrepare, NETWORK_RETRY_DELAY_MS)
                return
            }
            // A file the TV can't play after all
            if (transcodeInstead(player.exo.currentPosition)) return
            fail(error.errorCodeName)
        }
    }

    /** Asks Jellyfin for a transcode of the file playing directly, from [positionMs], once per item. False when there is nothing to fall back from. */
    private fun transcodeInstead(positionMs: Long): Boolean {
        val s = reporter.stream ?: return false
        if (s.method != PlayMethod.DIRECT_PLAY || triedTranscode) return false
        triedTranscode = true
        // Captured before the stop below resets it: the restart must not resurrect a group pause
        val wasPlaying = player.exo.playWhenReady
        reporter.stop(positionMs)
        // Silent while the server prepares the stream, instead of playing on from the start
        player.exo.stop()
        start(item, positionMs, s.audioIndex, s.subtitleIndex, s.mediaSourceId, direct = false, autoplay = wasPlaying)
        return true
    }

    private fun fail(reason: String) {
        chrome.showSpinner(false)
        // A stop the server sees as a failure, rather than someone leaving mid-film
        reporter.stop(player.exo.currentPosition, failed = true)
        Toast.makeText(context, string(R.string.playback_error, reason), Toast.LENGTH_LONG).show()
        close()
    }

    // --- Progress, end -------------------------------------------------------------------------

    /** Brings the bar and the times up to date while the controls show; the skip button follows the position either way. */
    private fun updateProgress() {
        val exo = player.exo
        val position = exo.currentPosition
        if (chrome.shown) {
            chrome.showProgress(durationMs(), position, exo.bufferedPosition)
        }
        skipper.update(position)
    }

    private fun durationMs() = player.exo.duration.takeIf { it > 0 } ?: reporter.stream?.durationMs ?: 0L

    /**
     * Schedules the next [updateProgress]: often while the controls show a playing film, and with
     * them hidden only when a segment starts or ends. Nothing runs while paused or buffering; the
     * player's callbacks start it again.
     */
    private fun scheduleTick() {
        mainHandler.removeCallbacks(tick)
        schedulePrefetch()
        val exo = player.exo
        if (!exo.isPlaying) return
        val delay = if (chrome.shown) TICK_MS else skipper.nextEdge(exo.currentPosition, TICK_MS, MAX_IDLE_TICK_MS) ?: return
        mainHandler.postDelayed(tick, delay)
    }

    /** The item playing next would play: the queue's next, already fetched, else the next episode asked of the server. */
    private fun peekNextItem(): MediaItem? = queue?.peekNext()?.let { queueItems[it] } ?: next

    /**
     * Puts the queue on [target] when playback starts it from outside the queue's own walk (an
     * episode picked in the panel, a remote "Play on"). An item the queue never held drops the
     * queue: its next would be wrong from here on.
     */
    private fun alignQueue(target: MediaItem) {
        val queue = queue ?: return
        if (queue.currentId == target.id) return
        if (!queue.jumpTo(target.id)) this.queue = null
    }

    /**
     * Asks for the next episode's stream, and has the player buffer its start, [PREFETCH_LEAD_MS]
     * before the credits (or the end, without them), so the switch doesn't wait on the server.
     */
    private fun schedulePrefetch() {
        mainHandler.removeCallbacks(prefetchCheck)
        if (peekNextItem() == null || prefetchJob != null || !player.exo.isPlaying || durationMs() <= 0) return
        val credits = skipper.segments.firstOrNull { it.type == MediaSegmentType.OUTRO }?.startMs ?: durationMs()
        mainHandler.postDelayed(prefetchCheck, (credits - PREFETCH_LEAD_MS - player.exo.currentPosition).coerceAtLeast(0))
    }

    private fun prefetchNext() {
        val target = peekNextItem() ?: return
        if (prefetchJob != null) return
        val startMs = settings.startPosition(target.resumeMs)
        val remembered = target.seriesId?.let(trackMemory::read)
        val bitrate = menus.maxBitrateMbps
        prefetchJob = scope.launch {
            val s = try {
                service.stream(target, startMs, remembered = remembered, maxBitrateMbps = bitrate, preferredAudio = settings.audioLanguage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The switch asks again, and shows the error if there is one
                return@launch
            }
            prefetched = Prefetched(target.id, startMs, remembered, bitrate, s)
            player.preload(s, startMs)
        }
    }

    private fun ended() {
        episodePanel.close()
        val s = reporter.stream ?: return close()
        reporter.stop(endStopPosition(player.exo.duration, player.exo.currentPosition, s.durationMs))
        if (peekNextItem() == null) {
            // No local next, but the group playlist may hold one (joined mid-playback with no
            // local queue): ask the server to advance everyone and let its PlayItem broadcast
            // load it here, instead of stopping the group and closing
            val groupPlaylistItemId = app.syncPlay.currentPlaylistItemId.takeIf { app.syncPlay.inGroup }
            if (groupPlaylistItemId != null && app.syncPlay.groupHasNext) {
                scope.launch { runCatching { session.syncPlayNextItem(groupPlaylistItemId) } }
                return
            }
            if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.STOP, player.exo.currentPosition)
            return close()
        }
        // The credits may already have brought the button up, and its countdown is under way
        if (!skipper.upNextShown) skipper.showUpNext()
    }

    /**
     * Plays the next item: the queue's next when there is one (its cursor moves with this), else
     * the episode that follows. [auto] is true when nobody asked for it (the countdown ran out),
     * which counts toward "Still watching?".
     */
    private fun playNext(auto: Boolean) {
        // In a group the server moves everyone: ask it to advance and let its PlayItem broadcast
        // drive the switch here. Switching locally as well double-drives the same item (and the
        // same-item branch can then seek the outgoing item back to its start).
        val groupPlaylistItemId = app.syncPlay.currentPlaylistItemId.takeIf { app.syncPlay.inGroup }
        // Only when the group's playlist actually holds a next item: this TV may have started
        // the group with a one-item queue, so the server has nothing to broadcast. Falling
        // through switches locally, and that start's SetNewQueue moves the group instead.
        if (groupPlaylistItemId != null && app.syncPlay.groupHasNext) {
            if (auto) autoplay.onAutoStarted()
            scope.launch { runCatching { session.syncPlayNextItem(groupPlaylistItemId) } }
            return
        }
        val target = peekNextItem() ?: return
        if (auto) autoplay.onAutoStarted()
        skipper.stopCountdown()
        queue?.next()
        val position = player.exo.currentPosition
        switchTo(target, advanceStopPosition(position, durationMs(), auto, skipper.upNextShown, skipper.segments))
    }

    /** Plays [target], an episode picked in the episodes panel, from its resume point. */
    private fun playEpisode(target: MediaItem) {
        skipper.stopCountdown()
        switchTo(target, player.exo.currentPosition)
    }

    /** Reports the stop of what plays at [stopAtMs] and starts [target] in its place. */
    private fun switchTo(target: MediaItem, stopAtMs: Long) {
        episodePanel.close()
        chapterPanel.close()
        menus.close()
        reporter.stop(stopAtMs)
        player.exo.pause()
        scrub.reset()
        next = null
        skipper.reset()
        triedTranscode = false
        // The next title is its own playback, whatever this screen opened on
        start(target, settings.startPosition(target.resumeMs), reported = true)
    }

    /** Puts the show's episodes over the video, which plays on behind them. */
    private fun openEpisodes() {
        if (!item.isEpisode || item.seriesId == null || episodePanel.isOpen) return
        chapterPanel.close()
        menus.close()
        chrome.setChrome(false)
        chrome.held = true
        // An episode with no show to list leaves the controls as they were
        if (!episodePanel.open(item)) {
            chrome.held = false
            chrome.setChrome(true)
        }
    }

    /** Puts the item's chapters over the video, where OK on one seeks there. */
    private fun openChapters() {
        if (chapters.isEmpty() || chapterPanel.isOpen) return
        episodePanel.close()
        menus.close()
        chrome.setChrome(false)
        chrome.held = true
        // Chapters that went away with the item leave the controls as they were
        if (!chapterPanel.open(item.headerTitle, chapters, player.exo.currentPosition)) {
            chrome.held = false
            chrome.setChrome(true)
        }
    }

    /** Seeks to the next (or previous) chapter start, when the item has chapters. */
    private fun seekChapter(next: Boolean) {
        val exo = player.exo
        val position = exo.currentPosition
        val target = if (next) nextChapterStart(chapters, position) else previousChapterStart(chapters, position)
        if (target != null) {
            exo.seekTo(target)
            if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, target)
        }
        updateProgress()
        chrome.scheduleHide()
    }

    private fun togglePause() {
        displayMatcher.dropAutoResume()
        val willPlay = !player.exo.playWhenReady
        player.exo.togglePlayback()
        if (app.syncPlay.inGroup) {
            reportSyncPlay(if (willPlay) SendCommandType.UNPAUSE else SendCommandType.PAUSE, player.exo.currentPosition)
        }
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player.exo
        val target = seekTarget(exo.currentPosition, deltaMs, durationMs())
        exo.seekTo(target)
        if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, target)
        updateProgress()
        // A skip lands right away, and a remote one should report it without waiting for the next tick
        if (reporter.started) reporter.progress()
        chrome.scheduleHide()
    }

    // --- Remote control ------------------------------------------------------------------------

    /** Another app's command: playstate goes to the video, the player's own keys stay here, the rest is device-wide. */
    override fun onRemoteCommand(command: RemoteCommand) {
        val sync = app.syncPlay
        val now = System.currentTimeMillis()
        when (command) {
            is RemoteCommand.Playstate -> applyPlaystate(command.request)
            is RemoteCommand.General -> when (command.command.name) {
                GeneralCommandType.TOGGLE_OSD -> chrome.setChrome(!chrome.shown)
                GeneralCommandType.SET_AUDIO_STREAM_INDEX -> indexArgument(command.command)?.let(menus::setAudio)
                GeneralCommandType.SET_SUBTITLE_STREAM_INDEX -> indexArgument(command.command)?.let(menus::setSubtitle)
                else -> super.onRemoteCommand(command)
            }
            // A Play that names another item is handled by MainActivity, which opens a player on it
            is RemoteCommand.Play -> {}
            // SyncPlay commands are timed by the server: the controller decides with this TV's position in hand
            is RemoteCommand.SyncPlayCommand -> sync.onCommand(
                command.command, now, player.exo.currentPosition, player.exo.isPlaying,
            )?.let(::applySyncPlayAction)
            is RemoteCommand.SyncPlayGroup -> {
                val act = sync.onGroupUpdate(command.update, now, player.exo.currentPosition)
                act?.let(::applySyncPlayAction)
                // The queue update naming this TV's item can land after READY already fired (its ready
                // report then had no playlist item to name): while the group is waiting, say ready again —
                // unless this update also starts a new item, whose fetch/load is still running and whose
                // Ready belongs to STATE_READY once actually buffered (saying it now would name the new
                // playlist item against the old item still loaded, and the server could time a PlayAt
                // onto the wrong item)
                if (sync.groupState == GroupStateType.WAITING && reportReadyImmediately(act)) reportSyncPlayReady()
            }
        }
    }

    /** Applies what Jellyfin's web or mobile player asked: the same acts as the TV's own keys. */
    private fun applyPlaystate(request: PlaystateRequest) {
        when (request.command) {
            // Stop reports before closing, like every other stop; the rest report after acting,
            // recording the echo away so the group's broadcast of them isn't applied twice
            PlaystateCommand.STOP -> {
                if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.STOP, player.exo.currentPosition)
                close()
            }
            PlaystateCommand.PAUSE -> {
                displayMatcher.dropAutoResume()
                player.exo.pause()
                if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.PAUSE, player.exo.currentPosition)
            }
            PlaystateCommand.UNPAUSE -> {
                player.exo.play()
                if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.UNPAUSE, player.exo.currentPosition)
            }
            PlaystateCommand.SEEK -> request.seekPositionTicks?.let { ticks ->
                val target = seekToMs(ticks / PlaybackService.TICKS_PER_MS)
                if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.SEEK, target)
            }
            PlaystateCommand.REWIND -> seekBy(-settings.skipBackMs)
            PlaystateCommand.FAST_FORWARD -> seekBy(settings.skipForwardMs)
            PlaystateCommand.PLAY_PAUSE -> togglePause()
            PlaystateCommand.NEXT_TRACK -> if (peekNextItem() != null) playNext(auto = false)
            PlaystateCommand.PREVIOUS_TRACK -> playPrevious()
        }
    }

    /** Seeks to a remote position, clamped to the film: a server can name a spot past the end. Returns the clamped target. */
    private fun seekToMs(positionMs: Long): Long {
        val end = durationMs()
        val target = if (end > 0) positionMs.coerceIn(0, end) else positionMs.coerceAtLeast(0)
        player.exo.seekTo(target)
        updateProgress()
        if (reporter.started) reporter.progress()
        chrome.scheduleHide()
        return target
    }

    /**
     * The item before this one: the queue's previous when there is a queue (its cursor steps
     * back with this), else the previous episode of the show, asked of the server. At the start
     * of a queue an episode still steps to the episode before the queue's first; on a film
     * there is nothing before it.
     */
    private fun playPrevious() {
        // As in playNext: in a group the server's PlayItem broadcast drives the switch here —
        // unless the group playlist has no previous item, when the local switch below (and its
        // SetNewQueue) moves the group instead of asking the server for an item it doesn't hold
        val groupPlaylistItemId = app.syncPlay.currentPlaylistItemId.takeIf { app.syncPlay.inGroup }
        if (groupPlaylistItemId != null && app.syncPlay.groupHasPrevious) {
            scope.launch { runCatching { session.syncPlayPreviousItem(groupPlaylistItemId) } }
            return
        }
        queue?.peekPrevious()?.let { id -> queueItems[id] }?.let { previous ->
            skipper.stopCountdown()
            queue?.previous()
            switchTo(previous, player.exo.currentPosition)
            return
        }
        val current = item
        if (!current.isEpisode) return
        skipper.stopCountdown()
        scope.launch {
            val previous = try {
                service.previousEpisode(current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            // Another item started while the lookup ran: the command belongs to what is gone
            if (previous == null || item.id != current.id) return@launch
            switchTo(previous, player.exo.currentPosition)
        }
    }

    /** A command's "Index" argument, whatever case Jellyfin sent the key in. */
    private fun indexArgument(command: GeneralCommand): Int? =
        command.arguments.entries.firstOrNull { it.key.equals("Index", ignoreCase = true) }?.value?.toIntOrNull()

    // --- SyncPlay groups -----------------------------------------------------------------------

    /** The scheduled group play: seek to the command's position, then play when its moment comes. */
    private val syncPlayPlay = Runnable {
        if (alive) player.exo.play()
    }

    /** The ping cadence: shortcut: the reported ping is the previous ping call's duration (its round trip), jellyfin-web measures over the socket instead; upgrade when the server's timing needs better than a REST round trip. */
    private var lastSyncPingMs = 0L
    private val syncPlayPingTick = Runnable {
        val sync = app.syncPlay
        if (!alive || !sync.inGroup) return@Runnable
        if (sync.pingDue(System.currentTimeMillis())) {
            scope.launch {
                val started = android.os.SystemClock.elapsedRealtime()
                try {
                    session.syncPlayPing(lastSyncPingMs)
                    lastSyncPingMs = (android.os.SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A group sync that can't reach the server carries on locally; the next tick tries again
                }
                sync.notePing(System.currentTimeMillis())
            }
        }
        scheduleSyncPlayPing()
    }

    private fun scheduleSyncPlayPing() {
        mainHandler.removeCallbacks(syncPlayPingTick)
        if (app.syncPlay.inGroup) mainHandler.postDelayed(syncPlayPingTick, SyncPlayController.PING_INTERVAL_MS)
    }

    /** Tells the group what this TV just did. Recorded first, so the server's echo of it is ignored. */
    private fun reportSyncPlay(type: SendCommandType, positionMs: Long) {
        val sync = app.syncPlay
        if (!sync.inGroup) return
        sync.recordSent(type, SyncPlayController.msToTicks(positionMs), System.currentTimeMillis())
        // A Stop is always followed by close(), which destroys this screen and cancels its scope
        // synchronously — on the screen scope the REST call could die before it landed. The app's
        // reportScope outlives the screen; the one-shot call completes and leaves nothing behind.
        val launchScope = if (type == SendCommandType.STOP) app.reportScope else scope
        launchScope.launch {
            try {
                when (type) {
                    SendCommandType.PAUSE -> session.syncPlayPause()
                    SendCommandType.UNPAUSE -> session.syncPlayUnpause()
                    SendCommandType.SEEK -> session.syncPlaySeek(SyncPlayController.msToTicks(positionMs))
                    SendCommandType.STOP -> session.syncPlayStop()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Group sync is best-effort: local playback already did the thing
            }
        }
    }

    /**
     * Buffered: ready for the server's timed play. Sent whenever a playlist item is named, even
     * while this TV already wants to play — a host that joins first and plays alone is in IDLE
     * with playWhenReady true, and suppressing Ready there leaves the group Waiting to its timeout.
     */
    private fun reportSyncPlayReady() {
        val sync = app.syncPlay
        if (!sync.inGroup || reporter.stream == null) return
        val request = sync.readyRequest(LocalDateTime.now(), player.exo.currentPosition, player.exo.isPlaying) ?: return
        scope.launch { runCatching { session.syncPlayReady(request) } }
    }

    private fun reportSyncPlayBuffering() {
        val sync = app.syncPlay
        if (!sync.inGroup || reporter.stream == null) return
        // Only a TV that wants to be playing counts as buffering: while paused (by the group, or
        // holding for a timed play's seek), a buffering spell is the seek landing, not a stall.
        // Reporting it flips the group back to Waiting, whose Pause cancels that timed play —
        // server and TV then chase each other in a loop and playback never resumes.
        if (!player.exo.playWhenReady) return
        val request = sync.bufferingRequest(LocalDateTime.now(), player.exo.currentPosition, player.exo.isPlaying) ?: return
        scope.launch { runCatching { session.syncPlayBuffering(request) } }
    }

    /** Applies a controller decision: the group's play/pause/seek/stop/item, at this TV's position. */
    private fun applySyncPlayAction(action: SyncPlayAction) {
        when (action) {
            is SyncPlayAction.PlayAt -> {
                mainHandler.removeCallbacks(syncPlayPlay)
                if (action.delayMs > 0) {
                    // Hold at the command's position until its moment, then play from there
                    player.exo.seekTo(action.positionMs)
                    mainHandler.postDelayed(syncPlayPlay, action.delayMs)
                } else {
                    // Already due (possibly late): start where the group playback should be now,
                    // not at the command-time position, which is stale by the lateness
                    player.exo.seekTo(action.expectedMs)
                    player.exo.play()
                }
                updateProgress()
                if (reporter.started) reporter.progress()
                chrome.scheduleHide()
            }
            is SyncPlayAction.Pause -> {
                displayMatcher.dropAutoResume()
                mainHandler.removeCallbacks(syncPlayPlay)
                player.exo.pause()
            }
            is SyncPlayAction.Stop -> {
                mainHandler.removeCallbacks(syncPlayPlay)
                close()
            }
            is SyncPlayAction.SeekTo -> seekToMs(action.positionMs)
            is SyncPlayAction.PlayItem -> playSyncPlayItem(action)
            is SyncPlayAction.MembershipChanged -> {
                updateWatchingIndicator()
                scheduleSyncPlayPing()
            }
        }
    }

    /** Loads the group's new item where the old one played, paused unless the group is playing it. */
    private fun playSyncPlayItem(action: SyncPlayAction.PlayItem) {
        if (action.itemId.toString() == item.id) {
            // Already loaded: no STATE_READY is coming, so a waiting group still needs its Ready here
            if (app.syncPlay.groupState == GroupStateType.WAITING) reportSyncPlayReady()
            return
        }
        pendingGroupItemId = action.itemId.toString()
        scope.launch {
            val target = try {
                session.item(action.itemId.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (pendingGroupItemId == action.itemId.toString()) pendingGroupItemId = null
                return@launch
            }
            // A newer group item (or a local start) superseded this fetch while it ran: starting
            // it now would drag the group back to the stale item with its SetNewQueue. Leaving
            // the group meanwhile (leave clears currentItemId) drops it the same way — the
            // inGroup check is the belt to that braces, in case the item matches again on rejoin
            if (!app.syncPlay.inGroup || app.syncPlay.currentItemId != action.itemId) {
                if (pendingGroupItemId == action.itemId.toString()) pendingGroupItemId = null
                return@launch
            }
            episodePanel.close()
            chapterPanel.close()
            menus.close()
            skipper.stopCountdown()
            reporter.stop(player.exo.currentPosition)
            player.exo.pause()
            scrub.reset()
            next = null
            skipper.reset()
            triedTranscode = false
            start(target, action.startMs, reported = true, autoplay = action.playing)
        }
    }

    /** The Watching-with-N line and button state, from the shared controller. */
    private fun updateWatchingIndicator() {
        val sync = app.syncPlay
        chrome.syncPlayButton.setOn(sync.inGroup)
        chrome.setWatching(
            when {
                !sync.inGroup -> null
                sync.watchingCount > 1 -> string(R.string.syncplay_watching_with, sync.watchingCount)
                else -> string(R.string.syncplay_watching)
            },
        )
    }

    // --- Keys and lifecycle --------------------------------------------------------------------

    /**
     * Back on top after a page covered this player (the groups page): membership may have moved
     * while hidden, so the Watching line and the group ping cadence refresh from the controller
     * instead of showing whatever they showed when the player was covered.
     */
    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (!first) {
            updateWatchingIndicator()
            scheduleSyncPlayPing()
        }
    }

    override fun onKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        // Someone is there: "Still watching?" starts over
        if (down) autoplay.onKey()
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && event.repeatCount == 0) {
                    displayMatcher.dropAutoResume()
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> {
                            player.exo.play()
                            if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.UNPAUSE, player.exo.currentPosition)
                        }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            player.exo.pause()
                            if (app.syncPlay.inGroup) reportSyncPlay(SendCommandType.PAUSE, player.exo.currentPosition)
                        }
                        else -> togglePause()
                    }
                    chrome.setChrome(true)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (down) seekBy(settings.skipForwardMs)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) seekBy(-settings.skipBackMs)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (down) playNext(auto = false)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
                if (down) seekChapter(next = true)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
                if (down) seekChapter(next = false)
                return true
            }
        }
        if (menus.isOpen || skipper.upNextShown || episodePanel.isOpen || chapterPanel.isOpen) return false
        if (chrome.shown) {
            // Down from the row of buttons opens the episodes, as their button does
            if (down && event.repeatCount == 0 && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && chrome.controlsFocused && item.isEpisode && item.seriesId != null) {
                openEpisodes()
                return true
            }
            if (down) chrome.scheduleHide()
            return false
        }
        // Controls hidden: the keys act on the video directly
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return false
        if (!down) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                if (chrome.skip.visibility == View.VISIBLE) skipper.skipSegment() else {
                    togglePause()
                    chrome.setChrome(true)
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                chrome.setChrome(true, autoHide = false)
                chrome.seekBar.requestFocus()
                scrub.scrub(if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1, event.repeatCount)
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> chrome.setChrome(true)
        }
        return true
    }

    override fun onBack(): Boolean {
        if (menus.close()) return true
        if (chapterPanel.isOpen) {
            chapterPanel.close()
            return true
        }
        if (episodePanel.isOpen) {
            episodePanel.close()
            return true
        }
        if (skipper.upNextShown) {
            close()
            return true
        }
        if (scrub.scrubbing) {
            scrub.cancel()
            return true
        }
        if (chrome.shown && player.exo.playWhenReady) {
            chrome.setChrome(false)
            return true
        }
        close()
        return true
    }

    override fun focusDefault() {
        chrome.playPause.requestFocus()
    }

    /** Pausing reports itself, through the player's play-when-ready callback. */
    override fun onPause() {
        displayMatcher.dropAutoResume()
        player.exo.pause()
    }

    /**
     * Leaving the app ends playback: the server saves the position only on a stop report, and a
     * TV going to sleep never comes back through Back to send one. The page below shows where it
     * stopped.
     */
    override fun onStop() {
        close()
    }

    /** Stops, reports where it stopped, and goes back. Removes this screen itself, never whatever covers it (the groups page). */
    private fun close() {
        if (activity.isFinishing) return
        activity.closeScreen(this)
    }

    override fun destroy() {
        mainHandler.removeCallbacks(retryPrepare)
        mainHandler.removeCallbacks(prefetchCheck)
        mainHandler.removeCallbacks(syncPlayPlay)
        mainHandler.removeCallbacks(syncPlayPingTick)
        // Group membership survives the player (the next play rejoins the same group); the socket
        // follows the page on top from here, so a closed player leaves no ghost behind it.
        reporter.stop(player.exo.currentPosition)
        displayMatcher.restore()
        player.release()
        trickplayLoader.release()
        super.destroy()
    }

    // Last, once every property above is set: the player starts calling back right away
    init {
        player.exo.addListener(listener)
        start(item, initialStartMs ?: settings.startPosition(item.resumeMs), initialAudioIndex, initialSubtitleIndex, initialMediaSourceId)
    }

    private companion object {
        const val TICK_MS = 250L
        const val MAX_IDLE_TICK_MS = 5_000L
        const val PREFETCH_LEAD_MS = 30_000L
    }
}

/**
 * Whether a playback started in the player reports and loads its item's marks: the start's own
 * [reported] when it gave one — a remote "Play on" and a queue switch always report, because
 * that item is its own playback whatever screen it landed on — else [inherited], the decision
 * the previous start settled on (the screen's flag on the first start), so a source trailer's
 * restarts stay silent and a reported item's restarts keep reporting.
 */
internal fun playbackReported(reported: Boolean?, inherited: Boolean): Boolean = reported ?: inherited

/**
 * Whether a group queue update may say Ready at once: only when it starts no new item. A
 * [SyncPlayAction.PlayItem] fetches and loads asynchronously, so an immediate Ready would name
 * the new playlist item while the old item is still loaded; the new item reports Ready from
 * STATE_READY once buffered. Same-item and late-queue updates (no action, or a seek) are safe.
 */
internal fun reportReadyImmediately(action: SyncPlayAction?): Boolean = action !is SyncPlayAction.PlayItem

/**
 * Whether Ready/Buffering reports are suppressed because a group [SyncPlayAction.PlayItem] fetch
 * is still loading: the report would name the new playlist item the controller already switched
 * to, at the old item's position, if the old item rebuffers (BUFFERING→READY) meanwhile. Once
 * the pending item's stream is the loaded one, its own ready spell reports normally.
 */
internal fun groupItemReadySuppressed(pendingGroupItemId: String?, loadedStreamItemId: String?): Boolean =
    pendingGroupItemId != null && pendingGroupItemId != loadedStreamItemId
