package cloud.rawkoon.tv.playback

import android.content.Context
import android.util.Log
import cloud.rawkoon.tv.data.FeaturePrefs
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.jellyfin.Chapter
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.LibraryQuery
import cloud.rawkoon.tv.jellyfin.LibrarySort
import cloud.rawkoon.tv.jellyfin.MediaInfo
import cloud.rawkoon.tv.jellyfin.MediaVersion
import cloud.rawkoon.tv.jellyfin.ServerVersionGate
import cloud.rawkoon.tv.jellyfin.chaptersOf
import cloud.rawkoon.tv.jellyfin.libraryAll
import cloud.rawkoon.tv.playback.profile.createDeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.extensions.delete
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.mediaSegmentApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.api.client.extensions.showApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.trickPlayApi
import org.jellyfin.sdk.api.client.extensions.videoApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.ServerVersion
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetSeasonsRequest
import org.jellyfin.sdk.model.api.request.PostCapabilitiesRequest

/**
 * Jellyfin's side of playback for one profile: asks the server how to play an item for this TV
 * (direct play, direct stream or transcode, from the official client's device profile), reports
 * progress so "Continue watching" stays right, and fetches what the controls need.
 */
class PlaybackService(private val context: Context, private val session: JellyfinSession) {
    private val api get() = session.api

    /** The Jellyfin server's address: the only one requests are sent the Authorization header for. */
    val serverUrl: String? get() = api.baseUrl

    /** The Authorization header for ExoPlayer and the trickplay tiles: the URLs carry no token. */
    val authorization: String by lazy {
        AuthorizationHeaderBuilder.buildHeader(
            clientName = api.clientInfo.name,
            clientVersion = api.clientInfo.version,
            deviceId = api.deviceInfo.id,
            deviceName = api.deviceInfo.name,
            accessToken = session.profile.jellyfinToken,
        )
    }

    /**
     * The versions [item] is held as: the ones its own read already carried when it has them,
     * else one read of the item asking for its media sources ([JellyfinSession.versions]).
     * Asking the server how to play it instead would open a playback session nobody plays, so
     * a menu that only wants to know whether there is a choice never pays for one; [stream]
     * still asks, with the picked version's id, when the choice is made.
     */
    suspend fun sources(item: MediaItem): List<MediaVersion> =
        item.versions.takeIf { it.isNotEmpty() } ?: session.versions(item.id)

    /**
     * [direct] false asks for a transcode, after a file the TV couldn't play after all. Jellyfin
     * ignores [audioIndex] and [subtitleIndex] unless [mediaSourceId] names the source they belong to.
     * [remembered], the tracks last picked on the item's show, overrides the server's own choice
     * when it finds tracks like them, and the profile's [preferredAudio] language when it finds one;
     * a track picked on the show wins over the preference. [maxBitrateMbps] replaces the setting's cap.
     */
    suspend fun stream(
        item: MediaItem,
        startMs: Long,
        audioIndex: Int? = null,
        subtitleIndex: Int? = null,
        mediaSourceId: String? = null,
        direct: Boolean = true,
        remembered: RememberedTracks? = null,
        maxBitrateMbps: Int = Prefs.maxBitrateMbps(context),
        preferredAudio: String = FeaturePrefs.AUDIO_AUTO,
    ): Stream {
        val itemId = JellyfinSession.parseId(item.id)
        val quality = ProfileSettings.read(context, maxBitrateMbps)
        val response = api.mediaInfoApi.getPostedPlaybackInfo(
            itemId = itemId,
            data = PlaybackInfoDto(
                userId = session.userId,
                startTimeTicks = startMs * TICKS_PER_MS,
                mediaSourceId = mediaSourceId,
                deviceProfile = profile(quality),
                maxStreamingBitrate = quality.maxBitrate,
                enableDirectPlay = direct,
                enableDirectStream = direct,
                enableTranscoding = true,
                audioStreamIndex = audioIndex,
                subtitleStreamIndex = subtitleIndex,
                allowVideoStreamCopy = true,
                allowAudioStreamCopy = true,
                autoOpenLiveStream = true,
            ),
        ).content
        response.errorCode?.let { throw PlaybackFailure(it.serialName) }
        // The version asked for by id wins over the server's order; no version asked for, the first is the default
        val source = pickSource(response.mediaSources, mediaSourceId) ?: throw PlaybackFailure("NoMediaSource")
        val (method, url) = when {
            source.supportsDirectPlay -> PlayMethod.DIRECT_PLAY to (
                source.path?.takeIf { source.isRemote }
                    ?: api.videoApi.getVideoStreamUrl(itemId = itemId, container = source.container, mediaSourceId = source.id, static = true, tag = source.eTag)
                )
            source.supportsDirectStream && source.transcodingUrl != null ->
                PlayMethod.DIRECT_STREAM to api.createUrl(source.transcodingUrl!!, ignorePathParameters = true)
            source.supportsTranscoding && source.transcodingUrl != null ->
                PlayMethod.TRANSCODE to api.createUrl(source.transcodingUrl!!, ignorePathParameters = true)
            else -> throw PlaybackFailure("NoCompatibleStream")
        }
        val streams = source.mediaStreams.orEmpty()
        val audio = streams.filter { it.type == MediaStreamType.AUDIO }.map { s ->
            Track(
                s.index, trackTitle(s.displayTitle, s.language, s.codec), s.language, s.codec, s.isExternal, null, null,
                name = s.title, channels = s.channels,
            )
        }
        val subtitles = streams.filter { it.type == MediaStreamType.SUBTITLE }.map { s ->
            Track(
                s.index, trackTitle(s.displayTitle, s.language, s.codec), s.language, s.codec, s.isExternal, s.deliveryMethod,
                s.deliveryUrl?.let { api.createUrl(it, ignorePathParameters = true) },
                name = s.title, forced = s.isForced, hearingImpaired = s.isHearingImpaired,
            )
        }
        val defaultAudio = playedAudioIndex(method, source.transcodingUrl, audioIndex, source.defaultAudioStreamIndex)
        val defaultSubtitle = subtitleIndex ?: source.defaultSubtitleStreamIndex ?: -1
        // The show's own picks and the profile's audio language, when neither was asked for already
        val remembered = remembered?.let { rememberedIndices(it, audio, subtitles) }
        // A track asked for is pinned for good: a stream the server built around another one is not asked for again
        val wantAudio = if (audioIndex == null) preferredAudioIndex(preferredAudio, audio, remembered?.first) else null
        val wantSubtitle = if (subtitleIndex == null) remembered?.second else null
        if ((wantAudio != null && wantAudio != defaultAudio) || (wantSubtitle != null && wantSubtitle != defaultSubtitle)) {
            // Only the kinds just worked out are pinned: the server still picks anything else
            return stream(item, startMs, wantAudio ?: audioIndex, wantSubtitle ?: subtitleIndex, source.id, direct, maxBitrateMbps = maxBitrateMbps)
        }
        return Stream(
            itemId = item.id,
            mediaSourceId = source.id,
            playSessionId = response.playSessionId,
            url = url,
            method = method,
            audio = audio,
            subtitles = subtitles,
            audioIndex = defaultAudio,
            subtitleIndex = defaultSubtitle,
            durationMs = source.runTimeTicks?.let { it / TICKS_PER_MS },
        )
    }

    private fun trackTitle(display: String?, language: String?, codec: String?): String =
        display?.takeIf { it.isNotBlank() } ?: listOfNotNull(MediaInfo.languageName(language), codec?.uppercase()).joinToString(" · ").ifEmpty { "?" }

    /** Start, progress and stop go out one at a time, in the order they were made, so a late progress can't land after the stop. */
    suspend fun reportStart(stream: Stream, positionMs: Long, paused: Boolean) {
        reported("start") {
            // Inside the reports' lock: a progress tick must not overtake the start it belongs after
            reportCapabilities(force = true)
            api.sessionApi.reportPlaybackStart(
                PlaybackStartInfo(
                    canSeek = true,
                    itemId = JellyfinSession.parseId(stream.itemId),
                    mediaSourceId = stream.mediaSourceId,
                    playSessionId = stream.playSessionId,
                    positionTicks = positionMs * TICKS_PER_MS,
                    isPaused = paused,
                    isMuted = false,
                    playMethod = stream.method,
                    audioStreamIndex = stream.audioIndex,
                    subtitleStreamIndex = stream.subtitleIndex,
                    repeatMode = RepeatMode.REPEAT_NONE,
                    playbackOrder = PlaybackOrder.DEFAULT,
                ),
            )
        }
    }

    /**
     * Tells Jellyfin this TV can be controlled by another app (pause, seek, volume, "Play on") and
     * which commands it implements. Home posts it once per session; a playback start forces one, so
     * a server that restarted while the app stayed open learns it again. A failed post is not
     * remembered and is not an error: this app never depends on it.
     */
    suspend fun reportCapabilities(force: Boolean = false) {
        val key = capabilityKey()
        if (!force && synchronized(reportedCapabilities) { key in reportedCapabilities }) return
        val posted = attempt("capabilities") {
            api.sessionApi.postCapabilities(
                PostCapabilitiesRequest(
                    id = null,
                    playableMediaTypes = RemoteCapabilities.playableMediaTypes,
                    supportedCommands = RemoteCapabilities.generalCommands,
                    supportsMediaControl = true,
                    supportsPersistentIdentifier = true,
                ),
            )
        }
        if (posted == null) return
        synchronized(reportedCapabilities) { reportedCapabilities += key }
    }

    /** What makes one session's capabilities its own: a changed profile, server or token posts again. */
    private fun capabilityKey(): String =
        listOf(session.profile.id, api.baseUrl.orEmpty(), session.profile.jellyfinToken, session.userId.toString(), api.deviceInfo.id)
            .joinToString("|")

    suspend fun reportProgress(stream: Stream, positionMs: Long, paused: Boolean) = reported("progress") {
        api.sessionApi.reportPlaybackProgress(
            PlaybackProgressInfo(
                canSeek = true,
                itemId = JellyfinSession.parseId(stream.itemId),
                mediaSourceId = stream.mediaSourceId,
                playSessionId = stream.playSessionId,
                positionTicks = positionMs * TICKS_PER_MS,
                isPaused = paused,
                isMuted = false,
                playMethod = stream.method,
                audioStreamIndex = stream.audioIndex,
                subtitleStreamIndex = stream.subtitleIndex,
                repeatMode = RepeatMode.REPEAT_NONE,
                playbackOrder = PlaybackOrder.DEFAULT,
            ),
        )
    }

    /** Reports the stop, and ends the server's transcode so it doesn't keep encoding for nobody. [failed] marks a stop the player gave up on. */
    suspend fun reportStop(stream: Stream, positionMs: Long, failed: Boolean = false) = reported("stop") {
        api.sessionApi.reportPlaybackStopped(
            PlaybackStopInfo(
                itemId = JellyfinSession.parseId(stream.itemId),
                mediaSourceId = stream.mediaSourceId,
                playSessionId = stream.playSessionId,
                positionTicks = positionMs * TICKS_PER_MS,
                failed = failed,
            ),
        )
        endTranscode(stream)
    }

    /**
     * Ends the server's transcode of [stream] so it doesn't keep encoding for nobody; a direct
     * play has no transcode to end. For a stream nothing is reported against (a trailer held as
     * a source of its feature, whose stop position would otherwise land on the feature), this
     * is all that is sent when it ends.
     */
    suspend fun endTranscode(stream: Stream) {
        if (stream.method == PlayMethod.DIRECT_PLAY || stream.playSessionId == null) return
        // Jellyfin 12 hides this endpoint from OpenAPI, so SDK 1.9 has no generated wrapper.
        attempt("end transcode") {
            api.delete<Unit>(
                pathTemplate = "/Videos/ActiveEncodings",
                queryParameters = mapOf("deviceId" to api.deviceInfo.id, "playSessionId" to stream.playSessionId),
            )
        }
    }

    suspend fun segments(itemId: String): List<Segment> = attempt("segments") {
        api.mediaSegmentApi.getItemSegments(
            itemId = JellyfinSession.parseId(itemId),
            includeSegmentTypes = listOf(MediaSegmentType.INTRO, MediaSegmentType.RECAP, MediaSegmentType.OUTRO, MediaSegmentType.PREVIEW),
        ).content.items.map { Segment(it.type, it.startTicks / TICKS_PER_MS, it.endTicks / TICKS_PER_MS) }
    } ?: emptyList()

    /**
     * The item's chapters, from the file's tags or Jellyfin's metadata; empty when it has none.
     * The library's item endpoint leaves them out unless they are asked for, so this asks.
     */
    suspend fun chapters(itemId: String): List<Chapter> = attempt("chapters") {
        api.libraryApi.getItems(
            GetItemsRequest(
                userId = session.userId,
                ids = listOf(JellyfinSession.parseId(itemId)),
                fields = listOf(ItemFields.CHAPTERS),
                limit = 1,
            ),
        ).content.items.firstOrNull()?.let(::chaptersOf).orEmpty()
    } ?: emptyList()

    /** The smallest set of thumbnails at least [minWidth] pixels wide, or the largest there is. */
    suspend fun trickplay(itemId: String, mediaSourceId: String?, minWidth: Int): Trickplay? = attempt("trickplay") {
        val id = JellyfinSession.parseId(itemId)
        val dto = api.libraryApi.getItem(itemId = id, userId = session.userId).content
        val byWidth = dto.trickplay?.let { all -> all[mediaSourceId ?: ""] ?: all.values.firstOrNull() } ?: return@attempt null
        val info = byWidth.values.sortedBy { it.width }.let { list -> list.firstOrNull { it.width >= minWidth } ?: list.lastOrNull() } ?: return@attempt null
        if (info.thumbnailCount <= 0 || info.interval <= 0) return@attempt null
        val source = mediaSourceId?.let { JellyfinSession.parseId(it) }
        Trickplay(info.width, info.height, info.tileWidth, info.tileHeight, info.thumbnailCount, info.interval) { tile ->
            api.trickPlayApi.getTrickplayTileImageUrl(itemId = id, width = info.width, index = tile, mediaSourceId = source)
        }
    }

    /** The episode after [episode] in its show, for playing on at the end. */
    suspend fun nextEpisode(episode: MediaItem): MediaItem? {
        val series = episode.seriesId ?: return null
        return attempt("next episode") {
            api.showApi.getEpisodes(
                GetEpisodesRequest(
                    seriesId = JellyfinSession.parseId(series),
                    userId = session.userId,
                    startItemId = JellyfinSession.parseId(episode.id),
                    isMissing = false,
                    limit = 2,
                    fields = listOf(ItemFields.OVERVIEW),
                ),
            ).content.items.getOrNull(1)?.let { MediaItem.from(it, session.images) }
        }
    }

    /**
     * The episode before [episode] in its show, for a remote PREVIOUS_TRACK: the one before it in
     * its season, or the last of the season before when it opens one. The player keeps no queue or
     * history, so this is what "previous" can honestly mean here. Episode numbers decide the order,
     * so a server that lists a season by name still steps correctly.
     */
    suspend fun previousEpisode(episode: MediaItem): MediaItem? {
        val series = episode.seriesId ?: return null
        return attempt("previous episode") {
            val season = episode.seasonId
            val inSeason = seasonEpisodes(series, season)
            previousEpisodeIn(inSeason, episode)?.let { return@attempt it }
            // Not in the list the server returned: nothing safe to go back to
            if (inSeason.none { it.id == episode.id }) return@attempt null
            // First of its season: the last episode of the season before, when there is one
            val seasons = api.showApi.getSeasons(
                GetSeasonsRequest(
                    seriesId = JellyfinSession.parseId(series),
                    userId = session.userId,
                    enableImages = false,
                    enableUserData = false,
                ),
            ).content.items
            val seasonAt = seasons.indexOfFirst { it.id.toString() == season }
            if (seasonAt <= 0) return@attempt null
            lastEpisodeIn(seasonEpisodes(series, seasons[seasonAt - 1].id.toString()))
        }
    }

    /** The episodes of [seriesId] as the server orders them, optionally of one [seasonId]. */
    private suspend fun seasonEpisodes(seriesId: String, seasonId: String?): List<MediaItem> =
        api.showApi.getEpisodes(
            GetEpisodesRequest(
                seriesId = JellyfinSession.parseId(seriesId),
                userId = session.userId,
                seasonId = seasonId?.let(JellyfinSession::parseId),
                isMissing = false,
                enableImages = false,
                enableUserData = false,
                limit = EPISODE_SCAN_LIMIT,
            ),
        ).content.items.map { MediaItem.from(it, session.images) }

    /**
     * Every episode of a show, season by season in the server's order, with the episode "Play"
     * would resume at (or the first in progress/unwatched) as the start: what "Play all" of a
     * show starts from and then walks through the series.
     */
    suspend fun seriesQueueItems(seriesId: String): Pair<List<MediaItem>, String?> {
        val episodes = session.seasons(seriesId).flatMap { seasonEpisodes(seriesId, it.id) }
        val resume = attempt("show resume") { session.nextEpisode(seriesId) }
        val startId = resume?.id?.takeIf { id -> episodes.any { it.id == id } } ?: resumeStartId(episodes)
        return episodes to startId
    }

    /** The playable titles of a whole library, collection or filtered grid, in the query's order. */
    suspend fun libraryQueueItems(types: List<BaseItemKind>, parentId: String?, query: LibraryQuery): List<MediaItem> =
        expandPlayable(session.libraryAll(types, parentId, query))

    /**
     * The playable titles behind [items], in their order: a movie or episode is itself, a show
     * is the episode it resumes at, and a collection (or anything else with children) is its
     * titles in release order, expanded the same way. An item that yields nothing — a show with
     * no episode, a failed read — is left out rather than failing the whole list, and a title
     * reached twice (a favorite show and its episode both listed) plays once.
     *
     * shortcut: expansion asks the server once per show, all at once; a grid of hundreds of
     * shows pressed for "Play all" waits on its slowest answer, which is still one press's wait,
     * not playback's.
     */
    suspend fun expandPlayable(items: List<MediaItem>): List<MediaItem> = coroutineScope {
        items.map { item ->
            async {
                try {
                    when (item.kind) {
                        MediaItem.Kind.MOVIE, MediaItem.Kind.EPISODE -> listOf(item)
                        MediaItem.Kind.SERIES -> session.nextEpisode(item.id)?.let { listOf(it) } ?: emptyList()
                        // A season has no file of its own, and its show's resume episode is not its first
                        MediaItem.Kind.SEASON -> emptyList()
                        else -> libraryQueueItems(
                            listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), item.id,
                            LibraryQuery(sort = LibrarySort.YEAR),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "queue expansion failed for ${item.id}", e)
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.id }
    }

    /** Runs [block], giving null (and a log line) when it fails; cancellation is not a failure. */
    private inline fun <T> attempt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed", e)
        null
    }

    private suspend fun reported(what: String, block: suspend () -> Unit) {
        reportLock.withLock { attempt(what) { block() } }
    }

    /**
     * The device profile is built once per combination of the settings it depends on and app run:
     * probing the decoders takes a moment. Changing any of them builds another on the next play.
     *
     * A profile built without the server's version (the call failed) is kept under its own key,
     * and stands in until a version reads: the version is asked again on the next play, and a
     * profile built from it replaces the fallback. Asking the version each time costs one request;
     * rebuilding the profile each time costs the decoder probing as well.
     */
    private suspend fun profile(quality: ProfileSettings): DeviceProfile = profileLock.withLock {
        val real = ProfileKey(quality, fallback = false)
        cachedProfiles[real]?.let { return@withLock it }
        val fallback = ProfileKey(quality, fallback = true)
        val cachedFallback = cachedProfiles[fallback]
        val version = attempt("server version") { ServerVersion.fromString(api.systemApi.getPublicSystemInfo().content.version.orEmpty()) }
        if (version == null && cachedFallback != null) return@withLock cachedFallback
        val built = withContext(Dispatchers.Default) {
            createDeviceProfile(
                context.applicationContext, version ?: FALLBACK_VERSION, quality.maxBitrate, quality.maxHeight,
                isAC3Enabled = quality.ac3Passthrough, downMixAudio = quality.downmixStereo, pgsDirectPlay = quality.pgsDirectPlay, assDirectPlay = quality.assDirectPlay,
                hdr10 = quality.hdr10, hdr10Plus = quality.hdr10Plus, dolbyVision = quality.dolbyVision,
            )
        }
        cachedProfiles[if (version == null) fallback else real] = built
        built
    }

    /** One cached profile: the settings it was built for, and whether the server's version was unreadable when it was. */
    private data class ProfileKey(val quality: ProfileSettings, val fallback: Boolean)

    companion object {
        const val TICKS_PER_MS = 10_000L
        private const val TAG = "PlaybackService"

        // shortcut: "previous episode" scans at most 500 episodes of a season; a longer show needs
        // the server's own previous-item query, which the episodes endpoint doesn't expose
        private const val EPISODE_SCAN_LIMIT = 500

        /**
         * The version the profile assumes when the server's can't be read: the oldest one this app
         * supports, so the profile asks for nothing a supported server can't do. It only decides
         * whether the profile is built for a 10.11-era server, which every supported one is.
         */
        private val FALLBACK_VERSION = ServerVersionGate.MINIMUM
        private val reportLock = Mutex()
        private val profileLock = Mutex()
        private val cachedProfiles = mutableMapOf<ProfileKey, DeviceProfile>()

        /** Sessions whose capabilities posted from this process; guarded by its own monitor. */
        private val reportedCapabilities = mutableSetOf<String>()
    }
}

class PlaybackFailure(val code: String) : Exception(code)

/**
 * The source to play out of those Jellyfin offered: the one [requestedId] names when it still
 * offers it (a version picked in a menu, or the one a track/quality restart must stay on),
 * else the first — which is also the default when nobody picked any version.
 */
internal fun pickSource(sources: List<MediaSourceInfo>, requestedId: String?): MediaSourceInfo? =
    sources.firstOrNull { requestedId != null && it.id == requestedId } ?: sources.firstOrNull()

private val AUDIO_STREAM_INDEX = Regex("[?&]AudioStreamIndex=(\\d+)", RegexOption.IGNORE_CASE)

/** The audio a server-built stream carries, read from its URL; null when the TV plays the file itself and picks the track. */
internal fun streamAudioIndex(method: PlayMethod, transcodingUrl: String?): Int? =
    if (method == PlayMethod.DIRECT_PLAY || transcodingUrl == null) null
    else AUDIO_STREAM_INDEX.find(transcodingUrl)?.groupValues?.get(1)?.toIntOrNull()

/**
 * The audio track that will actually play. A server-built stream's URL wins over both the
 * [requested] track and the server's [default]: it is what the server sends, and a plugin can
 * rewrite the default after building it. Labelling the requested track instead would show one
 * language while another plays.
 */
internal fun playedAudioIndex(method: PlayMethod, transcodingUrl: String?, requested: Int?, default: Int?): Int? =
    streamAudioIndex(method, transcodingUrl) ?: requested ?: default

/**
 * The audio to ask Jellyfin for: the track picked on the show when there is one, else the first
 * in the profile's [preference] language, else null (the server's own choice). A remembered
 * [rememberedIndex] wins over the preference: someone who picked a track on this show meant it.
 */
internal fun preferredAudioIndex(preference: String, tracks: List<Track>, rememberedIndex: Int? = null): Int? {
    rememberedIndex?.let { return it }
    if (preference == FeaturePrefs.AUDIO_AUTO) return null
    return tracks.firstOrNull { FeaturePrefs.audioMatches(preference, it.language) }?.index
}
