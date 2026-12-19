package cloud.rawkoon.tv.jellyfin

import cloud.rawkoon.tv.data.optIntOrNull
import cloud.rawkoon.tv.data.optStringOrNull
import java.util.Locale
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.VideoRange
import org.jellyfin.sdk.model.api.VideoRangeType
import org.json.JSONObject

/**
 * One playable file of a title, as Jellyfin offers it: a movie held twice (4K and 1080p,
 * theatrical and extended) has two [MediaVersion]s, and the player is asked for one by its
 * [id] as the stream's media source. Plain data, mapped once from the server's source, so
 * menus never touch the SDK. [resolution] and [hdr] are the labels the version picker shows,
 * read from the file's video stream.
 */
data class MediaVersion(
    val id: String,
    val name: String? = null,
    val container: String? = null,
    val sizeBytes: Long? = null,
    val bitrateBps: Int? = null,
    val resolution: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val hdr: String? = null,
) {
    /** Whether the video stream carries an HDR format worth naming in the picker. */
    val isHdr: Boolean get() = hdr != null

    /**
     * The picker's label: what tells the versions apart, resolution first — "4K · Dolby
     * Vision + HDR10+ · Movie.Extended · MKV · 24.1 GB · 38 Mbps". Blank when the server
     * said nothing that distinguishes it; the caller numbers those.
     */
    fun label(): String = listOfNotNull(
        resolution,
        hdr,
        name?.takeIf { it.isNotBlank() },
        container?.trim()?.trimStart('.')?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
        sizeBytes?.takeIf { it > 0 }?.let { sizeLabel(it) },
        bitrateBps?.takeIf { it > 0 }?.let { bitrateLabel(it) },
    ).joinToString(" · ")

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).putOpt("name", name).putOpt("container", container)
        .putOpt("sizeBytes", sizeBytes).putOpt("bitrateBps", bitrateBps)
        .putOpt("resolution", resolution).putOpt("width", width).putOpt("height", height)
        .putOpt("hdr", hdr)

    companion object {
        fun from(source: MediaSourceInfo): MediaVersion {
            val video = source.mediaStreams.orEmpty().firstOrNull { it.type == MediaStreamType.VIDEO }
            return MediaVersion(
                id = source.id.orEmpty(),
                name = source.name?.takeIf { it.isNotBlank() },
                container = source.container?.takeIf { it.isNotBlank() },
                sizeBytes = source.size,
                bitrateBps = source.bitrate ?: video?.bitRate,
                resolution = resolutionLabel(video?.height),
                width = video?.width,
                height = video?.height,
                hdr = hdrLabel(video),
            )
        }

        /** The compact versions of [sources], in the server's order; a source with no id can never be asked for, so it is left out. */
        fun fromList(sources: List<MediaSourceInfo>?): List<MediaVersion> =
            sources.orEmpty().mapNotNull { source -> source.id?.takeIf { it.isNotBlank() }?.let { from(source) } }

        fun fromJson(json: JSONObject): MediaVersion = MediaVersion(
            id = json.optString("id"),
            name = json.optStringOrNull("name"),
            container = json.optStringOrNull("container"),
            sizeBytes = if (json.has("sizeBytes") && !json.isNull("sizeBytes")) json.optLong("sizeBytes") else null,
            bitrateBps = json.optIntOrNull("bitrateBps"),
            resolution = json.optStringOrNull("resolution"),
            width = json.optIntOrNull("width"),
            height = json.optIntOrNull("height"),
            hdr = json.optStringOrNull("hdr"),
        )
    }
}

/** The version playback falls back to when none was picked: the first the server offers. */
fun defaultVersion(versions: List<MediaVersion>): MediaVersion? = versions.firstOrNull()

/** "4K", "1080p", "720p" or the app's word for SD, by the video's height; null when it has none. */
internal fun resolutionLabel(height: Int?): String? = when {
    height == null || height <= 0 -> null
    height >= 2000 -> "4K"
    height >= 1000 -> "1080p"
    height >= 700 -> "720p"
    else -> MediaWords.standardDefinition()
}

/**
 * The HDR format [video] carries, named as the picker words it, or null for SDR. The range
 * type Jellyfin reports decides; an unknown one falls back to the range, then to the colour
 * transfer (PQ travels with HDR10, the HLG curve with HLG).
 */
internal fun hdrLabel(
    type: VideoRangeType?,
    range: VideoRange? = null,
    colorTransfer: String? = null,
    hdr10PlusPresent: Boolean? = null,
): String? = when (type) {
    VideoRangeType.HDR10 -> if (hdr10PlusPresent == true) "HDR10+" else "HDR10"
    VideoRangeType.HDR10_PLUS -> "HDR10+"
    VideoRangeType.HLG -> "HLG"
    VideoRangeType.DOVI_WITH_HDR10_PLUS, VideoRangeType.DOVI_WITH_ELHDR10_PLUS -> "Dolby Vision + HDR10+"
    VideoRangeType.DOVI_WITH_HDR10 -> "Dolby Vision + HDR10"
    VideoRangeType.DOVI_WITH_HLG -> "Dolby Vision + HLG"
    VideoRangeType.DOVI, VideoRangeType.DOVI_WITH_SDR, VideoRangeType.DOVI_WITH_EL -> "Dolby Vision"
    VideoRangeType.SDR -> null
    // Unknown, or a Dolby Vision claim Jellyfin itself calls invalid: trust the plainer signals
    VideoRangeType.UNKNOWN, VideoRangeType.DOVI_INVALID, null -> when {
        range == VideoRange.HDR -> "HDR"
        colorTransfer.equals("smpte2084", ignoreCase = true) -> "HDR10"
        colorTransfer.equals("arib-std-b67", ignoreCase = true) -> "HLG"
        else -> null
    }
}

internal fun hdrLabel(video: MediaStream?): String? = video?.let {
    hdrLabel(it.videoRangeType, it.videoRange, it.colorTransfer, it.hdr10PlusPresentFlag)
}

/** A file size as the picker words it: "24.1 GB", or whole megabytes below a gigabyte. */
internal fun sizeLabel(bytes: Long): String = when {
    bytes >= GIB -> String.format(Locale.ROOT, "%.1f GB", bytes / GIB.toDouble())
    else -> String.format(Locale.ROOT, "%.0f MB", bytes / MIB.toDouble())
}

/** A bitrate as the picker words it: whole megabits when the number is round, else one decimal. */
internal fun bitrateLabel(bps: Int): String {
    val mbps = bps / 1_000_000.0
    return if (mbps % 1.0 == 0.0) String.format(Locale.ROOT, "%d Mbps", bps / 1_000_000)
    else String.format(Locale.ROOT, "%.1f Mbps", mbps)
}

private const val MIB = 1_048_576L
private const val GIB = 1_073_741_824L
