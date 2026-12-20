package cloud.rawkoon.tv.jellyfin

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.request.GetItemsRequest

/**
 * A trailer of a title: [local] is the library's own copy, which the player plays in the app; a
 * remote one lives at [url] (YouTube, usually) and opens in whatever app takes it. [name] is the
 * provider's label ("Official Trailer"). A trailer held as another media source of the title
 * itself has no item of its own: its [local] is the title, and [mediaSourceId] names the
 * source the player must ask Jellyfin for.
 */
data class Trailer(val name: String?, val local: MediaItem? = null, val url: String? = null, val mediaSourceId: String? = null)

/**
 * The trailer to offer: the first one the app can play itself, else the first it can open elsewhere.
 * A local file wins over a remote one because an Android TV often has nothing to open a URL with.
 */
fun chooseTrailer(trailers: List<Trailer>): Trailer? =
    trailers.firstOrNull { it.local != null } ?: trailers.firstOrNull { !it.url.isNullOrBlank() }

/** The all-zero id of an item the server built on the fly, which no playback call can name. */
private val NO_ID = UUID(0L, 0L)

/**
 * [id]'s trailers: the ones in the library first, then the remote URLs its metadata carries.
 *
 * One read of the item with the fields that carry them: a list response leaves `RemoteTrailers` and
 * `MediaSources` out unless a field asks for them, and asking here keeps the title read in
 * [JellyfinSession.details] as it is. Local trailers are separate library items (`LocalTrailers`),
 * so the player plays one by its own id. A trailer attached as another media source of the title
 * itself is offered too (see [sourceTrailers]): the player takes a media source id, so it plays
 * the title with that source, from the start rather than the title's resume point.
 */
suspend fun JellyfinSession.trailers(id: String): List<Trailer> = coroutineScope {
    val itemId = JellyfinSession.parseId(id)
    val local = async { readLocalTrailers(itemId) }
    val remote = async { readRemoteTrailers(itemId) }
    local.await() + remote.await()
}

/** The title's own trailer items, kept only when they carry a source the player can actually play. */
private suspend fun JellyfinSession.readLocalTrailers(itemId: UUID): List<Trailer> {
    val items = try {
        api.libraryApi.getLocalTrailers(itemId = itemId, userId = userId).content
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // No trailer list is not a failed page: the remote ones may still be there
        return emptyList()
    }
    return items.filter { playable(itemId, it) }.map { Trailer(it.name, local = MediaItem.from(it, images)) }
}

/**
 * Whether [dto] is an item of its own that the player can play by its id, rather than a source of
 * the title (or a server-built placeholder with no id to name). Shared with the extras read.
 */
internal fun playable(parentId: UUID, dto: BaseItemDto): Boolean {
    if (dto.id == parentId || dto.id == NO_ID) return false
    val sources = dto.mediaSources
    // A server that sent no sources at all is trusted; one that sent them must offer something to play
    return sources.isNullOrEmpty() || sources.any { it.supportsDirectPlay || it.supportsDirectStream || it.supportsTranscoding }
}

/**
 * Whether [source] is a trailer attached to the title itself: Jellyfin marks no such source, so
 * the file's own name carries the tell — a "trailer" token at the tail of the file name, just
 * before its extension ("Movie-trailer.mp4", "Movie.trailer.mkv", "Movie Trailer.mp4"). A folder
 * named Trailers, or a title that merely contains the word ("Trailer Park Boys"), does not make
 * the feature its own trailer. A file that says nothing is still offered as a version to play,
 * just not as the trailer.
 */
internal fun isTrailerSource(source: MediaSourceInfo): Boolean =
    listOfNotNull(source.name, source.path).any(::isTrailerFileName)

/** [value] (a source name or a path) names a trailer file: its file name ends in a trailer token. */
internal fun isTrailerFileName(value: String): Boolean {
    val file = value.replace('\\', '/').substringAfterLast('/')
    val withoutExtension = file.substringBeforeLast('.', file)
    return TRAILER_TAIL.containsMatchIn(file) || TRAILER_TAIL.containsMatchIn(withoutExtension)
}

private val TRAILER_TAIL = Regex("""(?i)(?:^|[\s.\-_])trailers?[\s\]]*$""")

/**
 * The trailers held as media sources of [item], in the server's order, each played as [item]
 * with its source named and from the start: the title's resume point belongs to the feature,
 * not to its trailer — and the player is told to report nothing for it, or the trailer's
 * positions would be written onto the feature (see `openTrailer`).
 */
internal fun sourceTrailers(item: MediaItem, sources: List<MediaSourceInfo>?): List<Trailer> {
    val trailer = item.copy(resumeMs = 0, progress = null)
    return sources.orEmpty().filter(::isTrailerSource)
        .mapNotNull { source -> source.id?.takeIf { it.isNotBlank() }?.let { Trailer(source.name, local = trailer, mediaSourceId = it) } }
}

/** The URLs the item's metadata holds (TMDB fills them for most films and shows), and its trailer sources. */
private suspend fun JellyfinSession.readRemoteTrailers(itemId: UUID): List<Trailer> {
    val dto = api.libraryApi.getItems(
        GetItemsRequest(
            userId = userId,
            ids = listOf(itemId),
            fields = listOf(ItemFields.REMOTE_TRAILERS, ItemFields.MEDIA_SOURCES),
            limit = 1,
        ),
    ).content.items.firstOrNull() ?: return emptyList()
    val remote = dto.remoteTrailers.orEmpty().mapNotNull { url -> url.url?.takeIf { it.isNotBlank() }?.let { Trailer(url.name, url = it) } }
    return sourceTrailers(MediaItem.from(dto, images), dto.mediaSources) + remote
}
