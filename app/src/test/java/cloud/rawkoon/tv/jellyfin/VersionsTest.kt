package cloud.rawkoon.tv.jellyfin

import cloud.rawkoon.tv.playback.Stream
import cloud.rawkoon.tv.playback.pickSource
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.IsoType
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.TransportStreamTimestamp
import org.jellyfin.sdk.model.api.Video3dFormat
import org.jellyfin.sdk.model.api.VideoRange
import org.jellyfin.sdk.model.api.VideoRangeType
import org.jellyfin.sdk.model.api.VideoType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class VersionsTest {
    private fun source(
        id: String,
        name: String? = null,
        container: String? = "mkv",
        size: Long? = null,
        bitrate: Int? = null,
        path: String? = null,
        streams: List<MediaStream>? = null,
    ) = MediaSourceInfo(
        protocol = MediaProtocol.FILE,
        id = id,
        path = path,
        encoderPath = null,
        encoderProtocol = MediaProtocol.FILE,
        type = MediaSourceType.DEFAULT,
        container = container,
        size = size,
        name = name,
        isRemote = false,
        eTag = null,
        runTimeTicks = null,
        readAtNativeFramerate = false,
        ignoreDts = false,
        ignoreIndex = false,
        genPtsInput = false,
        supportsTranscoding = false,
        supportsDirectStream = false,
        supportsDirectPlay = true,
        isInfiniteStream = false,
        useMostCompatibleTranscodingProfile = false,
        requiresOpening = false,
        openToken = null,
        requiresClosing = false,
        liveStreamId = null,
        bufferMs = null,
        requiresLooping = false,
        supportsProbing = false,
        videoType = VideoType.VIDEO_FILE,
        isoType = IsoType.DVD,
        video3dFormat = Video3dFormat.HALF_SIDE_BY_SIDE,
        mediaStreams = streams,
        mediaAttachments = null,
        formats = null,
        bitrate = bitrate,
        fallbackMaxStreamingBitrate = null,
        timestamp = TransportStreamTimestamp.NONE,
        requiredHttpHeaders = null,
        transcodingUrl = null,
        transcodingSubProtocol = MediaStreamProtocol.HTTP,
        transcodingContainer = null,
        analyzeDurationMs = null,
        defaultAudioStreamIndex = null,
        defaultSubtitleStreamIndex = null,
        hasSegments = false,
    )

    private fun video(height: Int?, type: VideoRangeType = VideoRangeType.UNKNOWN, range: VideoRange = VideoRange.UNKNOWN, transfer: String? = null) = MediaStream(
        type = MediaStreamType.VIDEO,
        codec = "hevc",
        width = height?.let { it * 16 / 9 },
        height = height,
        videoRangeType = type,
        videoRange = range,
        colorTransfer = transfer,
        isInterlaced = false,
        isDefault = false,
        isForced = false,
        isHearingImpaired = false,
        isOriginal = false,
        index = 0,
        isExternal = false,
        isTextSubtitleStream = false,
        supportsExternalStream = false,
    )

    @Test
    fun `resolutions are named by the video height`() {
        assertEquals("4K", resolutionLabel(2160))
        assertEquals("4K", resolutionLabel(2000))
        assertEquals("1080p", resolutionLabel(1080))
        assertEquals("1080p", resolutionLabel(1000))
        assertEquals("720p", resolutionLabel(720))
        assertEquals(MediaWords.standardDefinition(), resolutionLabel(480))
        assertNull(resolutionLabel(null))
        assertNull(resolutionLabel(0))
    }

    @Test
    fun `HDR formats are named from the range type, with plainer signals as fallback`() {
        assertEquals("HDR10", hdrLabel(VideoRangeType.HDR10))
        assertEquals("HDR10+", hdrLabel(VideoRangeType.HDR10, hdr10PlusPresent = true))
        assertEquals("HDR10+", hdrLabel(VideoRangeType.HDR10_PLUS))
        assertEquals("HLG", hdrLabel(VideoRangeType.HLG))
        assertEquals("Dolby Vision", hdrLabel(VideoRangeType.DOVI))
        assertEquals("Dolby Vision + HDR10", hdrLabel(VideoRangeType.DOVI_WITH_HDR10))
        assertEquals("Dolby Vision + HDR10+", hdrLabel(VideoRangeType.DOVI_WITH_HDR10_PLUS))
        assertNull(hdrLabel(VideoRangeType.SDR))
        assertEquals("HDR", hdrLabel(VideoRangeType.UNKNOWN, VideoRange.HDR))
        assertEquals("HDR10", hdrLabel(null, colorTransfer = "smpte2084"))
        assertEquals("HLG", hdrLabel(null, colorTransfer = "arib-std-b67"))
        assertNull(hdrLabel(null, VideoRange.SDR, "bt709"))
        assertNull(hdrLabel(null, null))
    }

    @Test
    fun `a source maps to its version, resolution and HDR from its video stream`() {
        val mapped = MediaVersion.from(
            source(
                id = "v4k", name = "Movie.Extended", size = 24L * 1_073_741_824L, bitrate = 38_000_000,
                streams = listOf(video(2160, VideoRangeType.DOVI_WITH_HDR10_PLUS)),
            ),
        )

        assertEquals("v4k", mapped.id)
        assertEquals("Movie.Extended", mapped.name)
        assertEquals("mkv", mapped.container)
        assertEquals(24L * 1_073_741_824L, mapped.sizeBytes)
        assertEquals(38_000_000, mapped.bitrateBps)
        assertEquals("4K", mapped.resolution)
        assertEquals("Dolby Vision + HDR10+", mapped.hdr)
    }

    @Test
    fun `an SDR source has no HDR label, and a source without streams still maps`() {
        val mapped = MediaVersion.from(source(id = "v1080", streams = listOf(video(1080, VideoRangeType.SDR))))

        assertEquals("1080p", mapped.resolution)
        assertNull(mapped.hdr)

        val bare = MediaVersion.from(source(id = "bare"))
        assertNull(bare.resolution)
        assertNull(bare.hdr)
    }

    @Test
    fun `the label puts what tells versions apart first, and drops the file name when the specs tell`() {
        val uhd = MediaVersion(
            id = "a", name = "Movie.Extended", container = "mkv", sizeBytes = 24L * 1_073_741_824L,
            bitrateBps = 38_000_000, resolution = "4K", hdr = "Dolby Vision + HDR10+",
        )
        // Resolution and HDR already say what sets this file apart: the long name stays out, so
        // the container, size and bitrate all fit the picker's one line
        assertEquals("4K · Dolby Vision + HDR10+ · MKV · 24.0 GB · 38 Mbps", uhd.label())

        val hd = MediaVersion(id = "b", container = ".mp4", sizeBytes = 6_000_000_000L, bitrateBps = 8_500_000, resolution = "1080p")
        assertEquals("1080p · MP4 · 5.6 GB · 8.5 Mbps", hd.label())

        // With no resolution or HDR to tell versions apart, the name is what differs
        val named = MediaVersion(
            id = "n", name = "Movie.Extended", container = "mkv", sizeBytes = 24L * 1_073_741_824L,
            bitrateBps = 38_000_000,
        )
        assertEquals("Movie.Extended · MKV · 24.0 GB · 38 Mbps", named.label())

        assertEquals("", MediaVersion(id = "c").label())
    }

    @Test
    fun `sizes and bitrates are worded plainly`() {
        assertEquals("24.0 GB", sizeLabel(24L * 1_073_741_824L))
        assertEquals("500 MB", sizeLabel(500L * 1_048_576L))
        assertEquals("38 Mbps", bitrateLabel(38_000_000))
        assertEquals("8.5 Mbps", bitrateLabel(8_500_000))
    }

    @Test
    fun `the picked source wins, and nobody picking leaves the first as the default`() {
        val sources = listOf(source("first"), source("second"))

        assertSame(sources[1], pickSource(sources, "second"))
        assertSame(sources[0], pickSource(sources, null))
        // A version the server no longer offers falls back to its first offer, not to nothing
        assertSame(sources[0], pickSource(sources, "gone"))
        assertNull(pickSource(emptyList(), "second"))
    }

    @Test
    fun `a track or quality restart asks for the version the playing stream came from`() {
        // TrackMenus restarts a stream with the previous stream's mediaSourceId; that id must
        // pick the same source back out of what the server offers for the restart
        val playing = Stream(
            itemId = "i", mediaSourceId = "second", playSessionId = "p", url = "u", method = PlayMethod.DIRECT_PLAY,
            audio = emptyList(), subtitles = emptyList(), audioIndex = 1, subtitleIndex = -1, durationMs = null,
        )
        val sources = listOf(source("first"), source("second"))

        assertEquals("second", pickSource(sources, playing.mediaSourceId)?.id)
    }

    @Test
    fun `sources without an id are not versions, and an item with two files offers a choice`() {
        val versions = MediaVersion.fromList(listOf(source("a"), source(""), source("b")))
        assertEquals(listOf("a", "b"), versions.map { it.id })
        assertEquals(emptyList<MediaVersion>(), MediaVersion.fromList(null))

        val item = item(versions)
        assertTrue(item.hasMultipleVersions)
        assertFalse(item(versions.take(1)).hasMultipleVersions)
        assertFalse(item(emptyList()).hasMultipleVersions)
    }

    @Test
    fun `a trailer held as a source is not a version of the feature`() {
        // The trailer is offered as the trailer elsewhere; the version picker must never offer
        // it as a file of the feature to pick between
        val versions = MediaVersion.fromList(
            listOf(
                source("feature"),
                source("trailer", name = "Movie-trailer.mp4"),
                source("feature2", name = "Movie.1080p"),
            ),
        )
        assertEquals(listOf("feature", "feature2"), versions.map { it.id })

        val featureAndTrailer = item(
            MediaVersion.fromList(
                listOf(source("feature"), source("trailer", name = "Movie-trailer.mp4")),
            ),
        )
        assertFalse(featureAndTrailer.hasMultipleVersions)
    }

    @Test
    fun `a cached trailer version from before the exclusion is dropped on read`() {
        val cached = item(listOf(MediaVersion(id = "f"), MediaVersion(id = "t", name = "Movie-trailer.mp4")))

        assertEquals(listOf("f"), MediaItem.fromJson(cached.toJson()).versions.map { it.id })
    }

    @Test
    fun `an item read carries its versions, and they survive the cache`() {
        val dto = BaseItemDto(
            id = UUID.fromString("11111111-1111-1111-1111-111111111111"),
            name = "Twice held",
            type = BaseItemKind.MOVIE,
            mediaSources = listOf(
                source("v4k", streams = listOf(video(2160, VideoRangeType.HDR10))),
                source("v1080", streams = listOf(video(1080, VideoRangeType.SDR))),
            ),
        )
        val mapped = MediaItem.from(dto, ImageUrls("https://jellyfin.example"))

        assertEquals(listOf("v4k", "v1080"), mapped.versions.map { it.id })
        assertEquals(listOf("4K", "1080p"), mapped.versions.map { it.resolution })
        assertEquals(mapped.versions, MediaItem.fromJson(mapped.toJson()).versions)

        // A cache written before versions were carried reads as unknown, not as a crash
        val old = item(emptyList()).toJson().apply { remove("versions") }
        assertEquals(emptyList<MediaVersion>(), MediaItem.fromJson(old).versions)
    }

    @Test
    fun `a trailer attached as a media source is offered, from the start, by its source id`() {
        val parent = item(emptyList()).copy(resumeMs = 5_000, progress = 0.4f)
        val feature = source("feature", name = "Movie.2024.2160p", path = "/lib/Movie.2024.mkv")
        val trailerSource = source("trailer", name = "Movie.trailer", path = "/lib/Movie-trailer.mp4")
        val teaser = source("teaser", name = "THE TEASER TRAILER")

        assertFalse(isTrailerSource(feature))
        assertTrue(isTrailerSource(trailerSource))
        assertTrue(isTrailerSource(teaser))
        assertTrue(isTrailerSource(source("spaced", name = "Movie Trailer", path = "/lib/Movie Trailer.mp4")))
        // The word elsewhere in the name — or only in its folder — makes nothing a trailer:
        // "Trailer Park Boys" must not have its feature offered as its own trailer
        assertFalse(isTrailerSource(source("park", name = "Trailer Park Boys: The Movie", path = "/lib/Trailers/Trailer Park Boys.mkv")))
        assertFalse(isTrailerSource(source("folder", name = "Movie.1080p", path = "/lib/Trailers/Movie.1080p.mkv")))

        val trailers = sourceTrailers(parent, listOf(feature, trailerSource, teaser))

        assertEquals(listOf("trailer", "teaser"), trailers.map { it.mediaSourceId })
        assertEquals(listOf(parent.id, parent.id), trailers.map { it.local?.id })
        assertTrue(trailers.all { it.local?.resumeMs == 0L && it.local?.progress == null })
        assertEquals(emptyList<Trailer>(), sourceTrailers(parent, listOf(feature)))
        assertEquals(emptyList<Trailer>(), sourceTrailers(parent, null))
    }

    private fun item(versions: List<MediaVersion>) = MediaItem(
        id = "1", kind = MediaItem.Kind.MOVIE, title = "Twice held", seriesName = null, episodeLabel = null, overview = "",
        year = 2026, runtimeMinutes = null, officialRating = null, communityRating = null, posterUrl = null, thumbUrl = null,
        backdropUrl = null, logoUrl = null, progress = null, played = false, versions = versions,
    )
}
