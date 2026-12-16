package cloud.rawkoon.tv.jellyfin

import java.util.UUID
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaType

/**
 * A title's special features (extras) — featurettes, deleted scenes, behind-the-scenes and the
 * like — as ordinary items mapped by [MediaItem.from], so the player starts one by its own id and
 * reports progress for it exactly as for a movie or an episode. A theme song (audio) or anything
 * else that is not a video is left out: the video player has nothing to show for it. One that the
 * server built on the fly, or that carries no playable source, is left out too (see [playable]).
 */
suspend fun JellyfinSession.extras(id: String): List<MediaItem> {
    val itemId = JellyfinSession.parseId(id)
    val dtos = api.libraryApi.getSpecialFeatures(itemId = itemId, userId = userId).content
    return playableExtras(itemId, dtos, images)
}

/**
 * The extras of [parentId] the player can actually play, in the server's order. An answer with no
 * media type (the SDK's UNKNOWN) is trusted: the type filter only turns away what the server says
 * is audio, a photo or a book.
 */
internal fun playableExtras(parentId: UUID, dtos: List<BaseItemDto>, images: ImageUrls): List<MediaItem> =
    dtos.filter { playable(parentId, it) && (it.mediaType == MediaType.VIDEO || it.mediaType == MediaType.UNKNOWN) }
        .map { MediaItem.from(it, images) }
