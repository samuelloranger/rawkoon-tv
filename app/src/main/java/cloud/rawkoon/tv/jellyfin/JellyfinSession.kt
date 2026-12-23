package cloud.rawkoon.tv.jellyfin

import android.content.Context
import cloud.rawkoon.tv.BuildConfig
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.data.Profile
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.android.androidDevice
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.remoteImageApi
import org.jellyfin.sdk.api.client.extensions.showApi
import org.jellyfin.sdk.api.client.extensions.suggestionApi
import org.jellyfin.sdk.api.client.extensions.syncPlayApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.api.client.extensions.userViewApi
import org.jellyfin.sdk.createJellyfin
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.BufferRequestDto
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.IgnoreWaitRequestDto
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.JoinGroupRequestDto
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.NewGroupRequestDto
import org.jellyfin.sdk.model.api.NextItemRequestDto
import org.jellyfin.sdk.model.api.PingRequestDto
import org.jellyfin.sdk.model.api.PlayRequestDto
import org.jellyfin.sdk.model.api.PreviousItemRequestDto
import org.jellyfin.sdk.model.api.ReadyRequestDto
import org.jellyfin.sdk.model.api.SeekRequestDto
import org.jellyfin.sdk.model.api.SetPlaylistItemRequestDto
import org.jellyfin.sdk.model.api.UpdateUserItemDataDto
import org.jellyfin.sdk.model.api.request.GetEpisodesRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetLatestMediaRequest
import org.jellyfin.sdk.model.api.request.GetNextUpRequest
import org.jellyfin.sdk.model.api.request.GetResumeItemsRequest
import org.jellyfin.sdk.model.api.request.GetSeasonsRequest
import org.jellyfin.sdk.model.api.request.GetSimilarItemsRequest
import org.jellyfin.sdk.model.api.request.GetSuggestionsRequest

/** The SDK, set up once with this app's name and the device id Jellyfin already knows this TV by. */
object JellyfinSdk {
    private var instance: Jellyfin? = null

    fun get(context: Context): Jellyfin {
        instance?.let { return it }
        // kotlin-logging defaults to SLF4J, which is not bundled on Android.
        System.setProperty("kotlin-logging-to-android-native", "true")
        return createJellyfin {
            this.context = context.applicationContext
            clientInfo = ClientInfo(name = "Rawkoon TV", version = BuildConfig.VERSION_NAME)
            // The SDK's own device id: the first RawkoonTV used it too, so its sessions stay valid.
            deviceInfo = androidDevice(context.applicationContext)
            apiClientFactory = BufferedBodies.factory
            socketConnectionFactory = BufferedBodies.factory
        }.also { instance = it }
    }
}

/** One profile's connection to its Jellyfin server. */
class JellyfinSession(context: Context, val profile: Profile) {
    val api: ApiClient = JellyfinSdk.get(context).createApi(profile.jellyfinUrl, profile.jellyfinToken)
    val images = ImageUrls(profile.jellyfinUrl)

    /** The account's server-side id; throws [InvalidJellyfinIdException] when the stored profile is damaged. */
    val userId: UUID = parseId(profile.jellyfinUserId)
    private val strings = context.applicationContext

    @Volatile private var versionChecked = false

    /**
     * Throws [JellyfinTooOldException] when the profile's server is below the supported version. Checked
     * once per session; a check that can't reach the server is left to the calls that follow.
     */
    suspend fun requireSupportedServer() {
        if (versionChecked) return
        try {
            ServerVersionGate.check(api)
            versionChecked = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: JellyfinTooOldException) {
            throw e
        } catch (e: Exception) {
            // Unreachable or refused: the rows fetch reports it
        }
    }

    /**
     * The home rows: continue watching, next up, the account's suggestions, then the latest additions
     * of each movie and show library, in the user's library order. Rows that come back empty are left
     * out, and a row that fails is dropped on its own; the call only fails when every row did.
     */
    suspend fun homeRows(fetch: HomeFetch = HomeFetch()): List<HomeRow> = withContext(Dispatchers.Default) { loadHomeRows(fetch) }

    /** Off the main thread (see [homeRows]): decoding the responses and mapping them is the cost. */
    private suspend fun loadHomeRows(fetch: HomeFetch): List<HomeRow> = coroutineScope {
        val resume = async {
            attempt {
                val items = api.libraryApi.getResumeItems(
                    GetResumeItemsRequest(userId = userId, limit = fetch.limit, fields = FIELDS, mediaTypes = listOf(MediaType.VIDEO), enableTotalRecordCount = false),
                ).content.items
                HomeRow("resume", strings.getString(R.string.row_resume), items.map { MediaItem.from(it, images) }, landscape = true)
            }
        }
        val nextUp = async {
            attempt {
                val items = api.showApi.getNextUp(
                    GetNextUpRequest(
                        userId = userId, limit = fetch.limit, fields = FIELDS, enableResumable = false, enableTotalRecordCount = false,
                        nextUpDateCutoff = fetch.nextUpCutoff(LocalDateTime.now(ZoneOffset.UTC)), enableRewatching = fetch.nextUpRewatching(),
                    ),
                ).content.items
                HomeRow("nextup", strings.getString(R.string.row_next_up), withoutSeries(items.map { MediaItem.from(it, images) }, Prefs.nextUpHidden(strings, profile.id)), landscape = true)
            }
        }
        val recommended = async {
            attempt {
                // The official client's parameters: videos, no total, in the server's own order. A
                // server that doesn't offer suggestions fails this row alone (see [Suggestions]).
                val items = api.suggestionApi.getSuggestions(
                    GetSuggestionsRequest(userId = userId, mediaType = listOf(MediaType.VIDEO), limit = fetch.limit, enableTotalRecordCount = false),
                ).content.items
                Suggestions.row(items.map { MediaItem.from(it, images) }, strings.getString(R.string.home_recommended))
            }
        }
        val latest = async {
            val views = attempt {
                api.userViewApi.getUserViews(userId = userId).content.items
                    .filter { it.collectionType == CollectionType.MOVIES || it.collectionType == CollectionType.TVSHOWS }
            }.getOrElse { return@async listOf(Result.failure(it)) }
            coroutineScope {
                views.map { view ->
                    async {
                        attempt {
                            val items = api.libraryApi.getLatestMedia(
                                GetLatestMediaRequest(userId = userId, parentId = view.id, limit = fetch.limit, fields = FIELDS),
                            ).content
                            HomeRow("latest:${view.id}", strings.getString(R.string.row_latest, view.name.orEmpty()), items.map { MediaItem.from(it, images) }, landscape = false)
                        }
                    }
                }.awaitAll()
            }
        }
        val results = listOf(resume.await(), nextUp.await(), recommended.await()) + latest.await()
        val rows = results.mapNotNull { it.getOrNull() }
        if (rows.isEmpty()) results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        rows.filter { it.items.isNotEmpty() }
    }

    /** Runs [block], keeping a failure as a value so one row can fail alone; cancellation still propagates. */
    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** A movie's or show's page: the item with its genres, studio, cast, and a show's span and counts. */
    suspend fun details(id: String): Details {
        val dto = api.libraryApi.getItem(itemId = parseId(id), userId = userId).content
        val item = MediaItem.from(dto, images)
        val people = dto.people.orEmpty().take(PEOPLE_LIMIT).map { p ->
            Person(
                id = p.id.toString(),
                name = p.name.orEmpty(),
                role = p.role?.takeIf { it.isNotBlank() } ?: p.type.serialName,
                imageUrl = p.primaryImageTag?.let { tag -> images.item(p.id, ImageType.PRIMARY, tag) },
            )
        }
        return Details(
            item = item,
            genres = dto.genres.orEmpty().take(3),
            studio = dto.studios?.firstOrNull()?.name,
            endYear = dto.endDate?.year,
            continuing = dto.status.equals("Continuing", ignoreCase = true),
            seasonCount = dto.childCount.takeIf { item.kind == MediaItem.Kind.SERIES },
            episodeCount = dto.recursiveItemCount?.takeIf { item.kind == MediaItem.Kind.SERIES },
            people = people,
            tmdbId = dto.providerIds?.get("Tmdb")?.toIntOrNull(),
        )
    }

    /** Series id to its TMDB id (0 when it has none), so a season or episode card costs one lookup per show, not one per focus. */
    private val seriesTmdb = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** The TMDB id of a show, read from the show itself once; null when it has none or the lookup failed. */
    suspend fun seriesTmdbId(seriesId: String): Int? {
        seriesTmdb[seriesId]?.let { return it.takeIf { id -> id > 0 } }
        val id = api.libraryApi.getItem(itemId = parseId(seriesId), userId = userId).content.providerIds?.get("Tmdb")?.toIntOrNull() ?: 0
        seriesTmdb[seriesId] = id
        return id.takeIf { it > 0 }
    }

    suspend fun seasons(seriesId: String): List<MediaItem> =
        api.showApi.getSeasons(GetSeasonsRequest(seriesId = parseId(seriesId), userId = userId, isMissing = false, fields = FIELDS + ItemFields.CHILD_COUNT)).content.items
            .map { MediaItem.from(it, images) }

    /** A season's episodes, with the media streams the chips need. */
    suspend fun episodes(seriesId: String, seasonId: String): List<MediaItem> =
        api.showApi.getEpisodes(
            GetEpisodesRequest(seriesId = parseId(seriesId), userId = userId, seasonId = parseId(seasonId), isMissing = false, fields = FIELDS + ItemFields.MEDIA_STREAMS),
        ).content.items.map { MediaItem.from(it, images) }

    /**
     * The quality of a show's files, across its episodes: what its page's chips say. Specials are
     * left out, so one old extra doesn't turn a 1080p show into "SD – 1080p".
     */
    suspend fun showMedia(seriesId: String): MediaInfo? =
        api.showApi.getEpisodes(
            GetEpisodesRequest(
                seriesId = parseId(seriesId),
                userId = userId,
                isMissing = false,
                fields = listOf(ItemFields.MEDIA_STREAMS),
                enableImages = false,
                enableUserData = false,
            ),
        ).content.items.filter { it.parentIndexNumber != 0 }.mapNotNull { MediaInfo.from(it.mediaStreams) }.let(MediaInfo::span)

    /**
     * The episode a show resumes at: the one in progress or the next unwatched one. A show watched
     * to the end has none, so it starts over at its first episode (not a special).
     */
    suspend fun nextEpisode(seriesId: String): MediaItem? {
        val next = api.showApi.getNextUp(GetNextUpRequest(userId = userId, seriesId = parseId(seriesId), limit = 1, fields = FIELDS, enableResumable = true))
            .content.items.firstOrNull()
        return (next ?: firstEpisode(seriesId))?.let { MediaItem.from(it, images) }
    }

    /** The first episode of a show's first season that isn't the specials (or of the specials, when that's all it has). */
    private suspend fun firstEpisode(seriesId: String): BaseItemDto? {
        val seasons = api.showApi.getSeasons(GetSeasonsRequest(seriesId = parseId(seriesId), userId = userId, isMissing = false)).content.items
        val season = seasons.firstOrNull { it.indexNumber != 0 } ?: seasons.firstOrNull() ?: return null
        return api.showApi.getEpisodes(
            GetEpisodesRequest(seriesId = parseId(seriesId), userId = userId, seasonId = season.id, isMissing = false, limit = 1, fields = FIELDS),
        ).content.items.firstOrNull()
    }

    suspend fun similar(id: String): List<MediaItem> =
        api.libraryApi.getSimilarItems(GetSimilarItemsRequest(itemId = parseId(id), userId = userId, limit = ROW_LIMIT, fields = FIELDS))
            .content.items.map { MediaItem.from(it, images) }

    suspend fun setPlayed(id: String, played: Boolean) {
        if (played) api.userDataApi.markPlayedItem(itemId = parseId(id), userId = userId) else api.userDataApi.markUnplayedItem(itemId = parseId(id), userId = userId)
    }

    /** Clears the resume point, so the server drops the item from Continue watching; the watched state stays as it is. */
    suspend fun clearResume(id: String) {
        api.userDataApi.updateItemUserData(itemId = parseId(id), userId = userId, data = UpdateUserItemDataDto(playbackPositionTicks = 0))
    }

    suspend fun setFavorite(id: String, favorite: Boolean) {
        if (favorite) api.userDataApi.markFavoriteItem(itemId = parseId(id), userId = userId) else api.userDataApi.unmarkFavoriteItem(itemId = parseId(id), userId = userId)
    }

    /** Whether this account may change artwork: the server keeps that to administrators. Null until [loadCanEditArt] answers. */
    @Volatile
    var canEditArt: Boolean? = null
        private set

    /** Reads the account's policy once; a failed read leaves [canEditArt] unknown, and the next call asks again. */
    suspend fun loadCanEditArt(): Boolean? {
        canEditArt?.let { return it }
        return try {
            (api.userApi.getCurrentUser().content.policy?.isAdministrator == true).also { canEditArt = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** One library item as it is now: after its artwork changed, its image URLs carry the new tags. */
    suspend fun item(id: String): MediaItem = MediaItem.from(api.libraryApi.getItem(itemId = parseId(id), userId = userId).content, images)

    /**
     * The files [id] is held as: one read of the item asking for its media sources, like the
     * trailer read's. A list response leaves them out unless asked, and asking everywhere
     * would weigh every row down with every file's streams, so only a menu or a title page
     * that may offer a version choice asks — once, and then the answer is the title's own.
     */
    suspend fun versions(id: String): List<MediaVersion> {
        val dto = api.libraryApi.getItems(
            GetItemsRequest(
                userId = userId,
                ids = listOf(parseId(id)),
                fields = listOf(ItemFields.MEDIA_SOURCES),
                limit = 1,
            ),
        ).content.items.firstOrNull()
        return MediaVersion.fromList(dto?.mediaSources)
    }

    /** The artwork of [type] the server's image providers offer for item [id], in the server's order (its language first). */
    suspend fun remoteArt(id: String, type: ImageType): List<RemoteArt> =
        api.remoteImageApi.getRemoteImages(itemId = parseId(id), type = type, limit = ART_LIMIT, includeAllLanguages = true)
            .content.images.orEmpty().mapNotNull { info ->
                val url = info.url ?: return@mapNotNull null
                RemoteArt(url, info.thumbnailUrl, info.providerName, info.width, info.height, info.language)
            }

    /**
     * Makes the image at [url] item [id]'s artwork of [type]; the server downloads and keeps it. A
     * poster replaces the one there; a backdrop is added after the item's others, so it is moved
     * first, where every page reads it. The others stay on the server.
     */
    suspend fun setArt(id: String, type: ImageType, url: String) {
        val itemId = parseId(id)
        api.remoteImageApi.downloadRemoteImage(itemId = itemId, type = type, imageUrl = url)
        if (type != ImageType.BACKDROP) return
        val count = api.libraryApi.getItem(itemId = itemId, userId = userId).content.backdropImageTags.orEmpty().size
        if (count > 1) api.imageApi.updateItemImageIndex(itemId, type, count - 1, 0)
    }

    // SyncPlay groups: the server owns membership and the playlist; the socket brings the updates.

    suspend fun syncPlayGroups(): List<GroupInfoDto> = api.syncPlayApi.syncPlayGetGroups().content

    suspend fun syncPlayGroup(id: UUID): GroupInfoDto = api.syncPlayApi.syncPlayGetGroup(id).content

    suspend fun syncPlayCreateGroup(name: String): GroupInfoDto =
        api.syncPlayApi.syncPlayCreateGroup(NewGroupRequestDto(name)).content

    suspend fun syncPlayJoinGroup(id: UUID) {
        api.syncPlayApi.syncPlayJoinGroup(JoinGroupRequestDto(id))
    }

    suspend fun syncPlayLeaveGroup() {
        api.syncPlayApi.syncPlayLeaveGroup()
    }

    suspend fun syncPlayReady(request: ReadyRequestDto) {
        api.syncPlayApi.syncPlayReady(request)
    }

    suspend fun syncPlayBuffering(request: BufferRequestDto) {
        api.syncPlayApi.syncPlayBuffering(request)
    }

    suspend fun syncPlayPing(pingMs: Long) {
        api.syncPlayApi.syncPlayPing(PingRequestDto(pingMs))
    }

    suspend fun syncPlayPause() {
        api.syncPlayApi.syncPlayPause()
    }

    suspend fun syncPlayUnpause() {
        api.syncPlayApi.syncPlayUnpause()
    }

    suspend fun syncPlaySeek(positionTicks: Long) {
        api.syncPlayApi.syncPlaySeek(SeekRequestDto(positionTicks))
    }

    suspend fun syncPlayStop() {
        api.syncPlayApi.syncPlayStop()
    }

    suspend fun syncPlaySetIgnoreWait(ignoreWait: Boolean) {
        api.syncPlayApi.syncPlaySetIgnoreWait(IgnoreWaitRequestDto(ignoreWait))
    }

    /** Makes [itemIds] the group's playlist, starting at [position]index from [startPositionTicks]. */
    suspend fun syncPlaySetNewQueue(itemIds: List<UUID>, position: Int, startPositionTicks: Long) {
        api.syncPlayApi.syncPlaySetNewQueue(PlayRequestDto(itemIds, position, startPositionTicks))
    }

    suspend fun syncPlayNextItem(playlistItemId: UUID) {
        api.syncPlayApi.syncPlayNextItem(NextItemRequestDto(playlistItemId))
    }

    suspend fun syncPlayPreviousItem(playlistItemId: UUID) {
        api.syncPlayApi.syncPlayPreviousItem(PreviousItemRequestDto(playlistItemId))
    }

    suspend fun syncPlaySetPlaylistItem(playlistItemId: UUID) {
        api.syncPlayApi.syncPlaySetPlaylistItem(SetPlaylistItemRequestDto(playlistItemId))
    }

    companion object {
        /** The most artwork choices asked for at once: TMDB alone can offer a hundred posters for a popular film. */
        private const val ART_LIMIT = 60
        private const val PEOPLE_LIMIT = 12
        private const val ROW_LIMIT = 20

        private val FIELDS = listOf(ItemFields.OVERVIEW, ItemFields.PRIMARY_IMAGE_ASPECT_RATIO, ItemFields.PROVIDER_IDS)

        /**
         * Jellyfin ids come with or without dashes. Throws [InvalidJellyfinIdException] for anything
         * else: a damaged stored profile id would otherwise be cut to 8 characters and crash in
         * [UUID.fromString], taking that profile's launch with it.
         */
        fun parseId(id: String): UUID {
            val hex = id.replace("-", "")
            if (hex.length != 32 || hex.any { it !in HEX }) throw InvalidJellyfinIdException(id)
            return UUID.fromString("${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}")
        }

        private const val HEX = "0123456789abcdefABCDEF"
    }
}

/** True when the server answered 401: the session ended, so retrying can't help. */
fun Exception.isSessionEnded() = this is InvalidStatusException && status == 401

/**
 * An id that isn't a UUID. [value] is what was stored or answered with: for a profile's own user id
 * it means the profile is damaged and has to sign in again, since no retry can make it valid.
 */
class InvalidJellyfinIdException(val value: String) : Exception("Not a Jellyfin id: $value")
