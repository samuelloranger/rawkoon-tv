package cloud.rawkoon.tv.jellyfin

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.request.GetItemsRequest

/**
 * A trailer of a title: [local] is the library's own copy, which the player plays in the app; a
 * remote one lives at [url] (YouTube, usually) and opens in whatever app takes it. [name] is the
 * provider's label ("Official Trailer").
 */
data class Trailer(val name: String?, val local: MediaItem? = null, val url: String? = null)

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
 * itself has no id to play and is left out: the player has no way to name a source.
 * `shortcut: a trailer attached as an extra media source of the title is not offered, upgrade when
 * the player takes a media source id`.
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

/** The URLs the item's metadata holds (TMDB fills them for most films and shows). */
private suspend fun JellyfinSession.readRemoteTrailers(itemId: UUID): List<Trailer> {
    val dto = api.libraryApi.getItems(
        GetItemsRequest(
            userId = userId,
            ids = listOf(itemId),
            fields = listOf(ItemFields.REMOTE_TRAILERS, ItemFields.MEDIA_SOURCES),
            limit = 1,
        ),
    ).content.items.firstOrNull()
    return dto?.remoteTrailers.orEmpty().mapNotNull { url -> url.url?.takeIf { it.isNotBlank() }?.let { Trailer(url.name, url = it) } }
}
