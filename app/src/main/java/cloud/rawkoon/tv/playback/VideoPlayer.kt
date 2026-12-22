package cloud.rawkoon.tv.playback

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.SubtitleView
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod

/**
 * ExoPlayer set up as the official client does it (decoder fallback, the ffmpeg extension for
 * audio the TV can't decode, wider TS timestamp search), with Jellyfin's auth header on requests addressed to
 * [serverUrl] and Jellyfin's track numbers mapped onto ExoPlayer's tracks. [seekBackMs] and
 * [seekForwardMs] are how far the rewind and fast-forward buttons and keys seek. [ass] has libass
 * draw ASS/SSA subtitles, once [attachAss] put its layer over the picture. [preload] buffers the
 * start of the next item while this one plays.
 */
@OptIn(UnstableApi::class)
class VideoPlayer(context: Context, authorization: String, serverUrl: String?, seekBackMs: Long, seekForwardMs: Long, ass: Boolean) {
    private val trackSelector: DefaultTrackSelector
    val exo: ExoPlayer
    private val preloads: DefaultPreloadManager

    /** The next item being buffered, the stream it is for and where it starts, and the preloaded item now playing, removed once the player moves off it. */
    private var preloaded: Triple<ExoItem, Stream, Long>? = null
    private var playingPreloaded: ExoItem? = null

    /** What the next track change should apply, once ExoPlayer has listed the tracks. */
    private var pending: Pair<Int?, Int>? = null
    private var stream: Stream? = null
    private val assHandler = if (ass) AssHandler(AssRenderType.OVERLAY_OPEN_GL) else null

    init {
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("RawkoonTV")
            .setAllowCrossProtocolRedirects(true)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 3)
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val assParsers = assHandler?.let(::AssSubtitleParserFactory)
        val segments = DefaultDataSource.Factory(context, http)
        val sources = DefaultMediaSourceFactory(ResolvingDataSource.Factory({ NegativeTfdtDataSource(segments.createDataSource()) }) { spec ->
            // Only requests addressed to Jellyfin carry the token (a remote direct-play URL does not); a redirect off Jellyfin still re-sends it
            if (sendsAuthorization(serverUrl, spec.uri.toString())) spec.withAdditionalHeaders(mapOf("Authorization" to authorization)) else spec
        }, if (assHandler != null && assParsers != null) extractors.withAssMkvSupport(assParsers, assHandler) else extractors)
        // Side-loaded .ass files go through the parser factory rather than an extractor
        assParsers?.let(sources::setSubtitleParserFactory)
        // The player and the preloader share their sources, renderers and loading thread, so a buffered item plays as is
        val builder = DefaultPreloadManager.Builder(context) { _ ->
            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(preloaded?.third ?: 0L, PRELOAD_MS)
        }
            .setMediaSourceFactory(sources)
            .setRenderersFactory(assHandler?.let(renderers::withAssSupport) ?: renderers)
            .setTrackSelectorFactory { ctx ->
                DefaultTrackSelector(ctx).apply {
                    parameters = buildUponParameters()
                        .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
                        // Jellyfin lists an SDR re-encode beside an HDR stream copy at the same bitrate, and Media3 1.11
                        // may take it (androidx/media#3135): prefer Dolby Vision, then HEVC, over H.264
                        .setPreferredVideoMimeTypes(MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.VIDEO_H265)
                        .build()
                }
            }
        // One load control for both, so their buffers share the budget this device's heap allows
        bufferTargets(context.getSystemService(ActivityManager::class.java).memoryClass)?.let { targets ->
            builder.setLoadControl(
                DefaultLoadControl.Builder()
                    .setTargetBufferBytes(targets.player)
                    .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, targets.preload)
                    .build(),
            )
        }
        exo = builder.buildExoPlayer(
            ExoPlayer.Builder(context)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                .setSeekBackIncrementMs(seekBackMs)
                .setSeekForwardIncrementMs(seekForwardMs),
        )
        trackSelector = exo.trackSelector as DefaultTrackSelector
        preloads = builder.build()
        assHandler?.init(exo)
        exo.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                pending?.let { (audio, subtitle) -> if (applyTracks(audio, subtitle)) pending = null }
            }
        })
    }

    /** Puts libass's layer in [view], where it draws ASS/SSA subtitles over the picture. */
    fun attachAss(view: SubtitleView?) {
        assHandler?.let { view?.withAssSupport(it) }
    }

    /** Plays [stream] from [startMs], with its chosen audio and subtitle tracks. */
    fun load(stream: Stream, startMs: Long) {
        this.stream = stream
        val previous = playingPreloaded
        playingPreloaded = null
        val ready = preloaded?.takeIf { (_, s, start) -> s == stream && start == startMs }
        val source = ready?.let { preloads.getMediaSource(it.first) }
        if (source != null) {
            exo.setMediaSource(source, startMs)
            playingPreloaded = ready.first
            preloaded = null
        } else {
            // Another stream of the preloaded item replaces it; reloading the item playing keeps the next one's
            if (preloaded?.second?.itemId == stream.itemId) dropPreload()
            exo.setMediaItem(exoItem(stream), startMs)
        }
        // Released only now that the player has moved on to another source
        previous?.let(preloads::remove)
        pending = localAudioIndex(stream) to stream.subtitleIndex
        exo.prepare()
        exo.playWhenReady = true
    }

    /**
     * Starts buffering [next] from [startMs], for a [load] of the same stream later. Only a file
     * played directly: a transcode would have the server encode an episode that may never play.
     * Not with ASS subtitles on either side, as libass keeps one state for the item playing.
     */
    fun preload(next: Stream, startMs: Long) {
        dropPreload()
        if (next.method != PlayMethod.DIRECT_PLAY) return
        if (assHandler != null && (hasAss(next) || stream?.let(::hasAss) == true)) return
        val item = exoItem(next)
        preloaded = Triple(item, next, startMs)
        preloads.add(item, 0)
        preloads.invalidate()
    }

    private fun dropPreload() {
        preloaded?.let { preloads.remove(it.first) }
        preloaded = null
    }

    private fun hasAss(stream: Stream) = stream.subtitles.any { it.codec?.lowercase() in setOf("ass", "ssa") }

    private fun exoItem(stream: Stream): ExoItem {
        val subtitles = stream.subtitles.filter(::sideLoads).mapNotNull { track ->
            val mime = subtitleMime(track.codec) ?: return@mapNotNull null
            ExoItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
                .setId(externalId(track.index))
                .setMimeType(mime)
                .setLanguage(track.language)
                .setLabel(track.title)
                .build()
        }
        // Jellyfin's HLS playlists cover the whole item, so a transcode is sought like a file
        return ExoItem.Builder()
            .setUri(stream.url)
            .setMimeType(if (stream.method == PlayMethod.DIRECT_PLAY) null else MimeTypes.APPLICATION_M3U8)
            .setSubtitleConfigurations(subtitles)
            .build()
    }

    /** True when the choice can be made here; false when the server must make a new stream (burned-in subtitles, a transcode). */
    fun canSwitchLocally(audio: Int?, subtitle: Int): Boolean = stream?.let { canSwitchTracks(it, audio, subtitle) } ?: false

    fun select(audio: Int?, subtitle: Int) {
        if (!applyTracks(audio, subtitle)) pending = audio to subtitle
    }

    /**
     * Selects tracks by Jellyfin index. Embedded tracks keep the file's order, so the n-th
     * embedded audio (or subtitle) stream is ExoPlayer's n-th group of that type. False when a
     * requested track is not one the player has: an external audio track is a separate file the
     * direct play never opened, so only a new stream from the server can bring it in.
     */
    private fun applyTracks(audio: Int?, subtitle: Int): Boolean {
        val s = stream ?: return false
        val groups = exo.currentTracks.groups
        if (groups.isEmpty()) return false
        val builder = trackSelector.buildUponParameters()
        var applied = true
        if (s.method == PlayMethod.DIRECT_PLAY && audio != null) {
            val embedded = s.audio.filter { !it.external }
            val group = groups.filter { it.type == C.TRACK_TYPE_AUDIO }.getOrNull(embedded.indexOfFirst { it.index == audio })
            if (group == null) applied = false else builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
        }
        val track = s.subtitles.firstOrNull { it.index == subtitle }
        val textGroups = groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val group = when {
            track == null -> null
            track.delivery == SubtitleDeliveryMethod.EXTERNAL -> textGroups.firstOrNull { g -> (0 until g.length).any { g.getTrackFormat(it).id?.endsWith(externalId(track.index)) == true } }
            track.delivery == SubtitleDeliveryMethod.EMBED -> textGroups.filter { g -> (0 until g.length).none { g.getTrackFormat(it).id?.contains(EXTERNAL_PREFIX) == true } }
                .getOrNull(embeddedPosition(s.subtitles, track))
            // In an HLS transcode the chosen subtitle is the manifest's, whatever side-loaded ones sit beside it
            else -> textGroups.firstOrNull { g -> (0 until g.length).none { g.getTrackFormat(it).id?.contains(EXTERNAL_PREFIX) == true } }
        }
        if (group == null || track == null || track.delivery == SubtitleDeliveryMethod.ENCODE) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
        }
        trackSelector.parameters = builder.build()
        return applied
    }

    fun release() {
        exo.release()
        preloads.release()
        // libass's renderer, tracks and fonts are native memory
        assHandler?.release()
    }

    private companion object {
        const val EXTERNAL_PREFIX = "jf-ext-"

        /** How much of the next item [preload] buffers: enough to start without waiting. */
        const val PRELOAD_MS = 10_000L

        fun externalId(index: Int) = "$EXTERNAL_PREFIX$index"
    }
}

/** What the playing item and the preloaded next one may each buffer, in bytes. */
internal data class BufferTargets(val player: Int, val preload: Int)

/**
 * Buffer targets on a device whose app heap is [heapMiB], or null to keep media3's defaults. Buffered
 * media lives in the Java heap, and the default (~125 MiB per player) fills most of a 192 MiB heap
 * during 4K playback, with the preloaded next item on top. Below that default, a third of the heap is
 * shared: a quarter of it for the preload (a few seconds of 4K, enough to start at once), the rest for
 * playback. Larger heaps keep the defaults; the preload stops at its own short range there anyway.
 */
@OptIn(UnstableApi::class)
internal fun bufferTargets(heapMiB: Int): BufferTargets? {
    val third = heapMiB / 3 * 1024 * 1024
    if (third >= DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE) return null
    val preload = third / 4
    return BufferTargets(player = third - preload, preload = preload)
}

/** True when [requestUrl] is addressed to the same host and port as [serverUrl], default ports normalised. */
internal fun sendsAuthorization(serverUrl: String?, requestUrl: String): Boolean {
    val server = serverUrl?.let(::authorityOf) ?: return false
    return server == authorityOf(requestUrl)
}

private fun authorityOf(url: String): String? = runCatching {
    val uri = java.net.URI(url)
    val port = uri.port.takeIf { it >= 0 } ?: if (uri.scheme.equals("https", true)) 443 else 80
    uri.host.lowercase() + ":" + port
}.getOrNull()

private fun subtitleMime(codec: String?) = when (codec?.lowercase()) {
    "srt", "subrip" -> MimeTypes.APPLICATION_SUBRIP
    "vtt", "webvtt" -> MimeTypes.TEXT_VTT
    "ttml" -> MimeTypes.APPLICATION_TTML
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    else -> null
}

/**
 * Where [track] sits among the file's own subtitles, which is its ExoPlayer text group. Every embedded
 * subtitle counts, also those the server would burn in (ASS without libass, PGS when off): ExoPlayer
 * lists them all.
 */
internal fun embeddedPosition(subtitles: List<Track>, track: Track) = subtitles.filter { !it.external }.indexOf(track)

/** True for a subtitle [VideoPlayer.load] hands to ExoPlayer as its own file, so selecting it needs no new stream. */
internal fun sideLoads(track: Track) = track.delivery == SubtitleDeliveryMethod.EXTERNAL && track.url != null && subtitleMime(track.codec) != null

/**
 * Whether [stream] can take [audio] and [subtitle] without a new one. A transcode keeps its audio;
 * its subtitles change here when they go off or to a side-loaded file, but not when they are burned
 * into the picture (the picture would keep them) and not to a kind that needs the server.
 */
internal fun canSwitchTracks(stream: Stream, audio: Int?, subtitle: Int): Boolean {
    if (stream.method != PlayMethod.DIRECT_PLAY) {
        val burnedIn = stream.subtitles.firstOrNull { it.index == stream.subtitleIndex }?.delivery == SubtitleDeliveryMethod.ENCODE
        val target = stream.subtitles.firstOrNull { it.index == subtitle }
        return audio == stream.audioIndex && (subtitle == stream.subtitleIndex || (!burnedIn && (subtitle == -1 || (target != null && sideLoads(target)))))
    }
    // An external audio track is a separate file the direct play never opened: only the server can mux it in
    if (audio != null && stream.audio.any { it.index == audio && it.external }) return false
    val sub = stream.subtitles.firstOrNull { it.index == subtitle }
    return sub == null || sub.delivery == SubtitleDeliveryMethod.EMBED || sideLoads(sub)
}

/** The audio index [VideoPlayer] can select by itself: a direct play only carries the file's embedded tracks. */
internal fun localAudioIndex(stream: Stream): Int? =
    stream.audioIndex?.takeIf { index -> stream.method != PlayMethod.DIRECT_PLAY || stream.audio.any { it.index == index && !it.external } }
