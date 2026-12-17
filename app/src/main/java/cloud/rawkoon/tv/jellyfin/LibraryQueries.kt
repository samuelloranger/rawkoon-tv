package cloud.rawkoon.tv.jellyfin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.extensions.genreApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.studioApi
import org.jellyfin.sdk.api.client.extensions.yearApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetGenresRequest
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import org.jellyfin.sdk.model.api.request.GetStudiosRequest
import org.jellyfin.sdk.model.api.request.GetYearsRequest
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/** How the library grids can be ordered; [newestFirst] is the direction that reads naturally for it. */
enum class LibrarySort(val keys: List<ItemSortBy>, val newestFirst: Boolean) {
    // Bulk additions share a timestamp: the name keeps their order stable from one page to the next
    ADDED(listOf(ItemSortBy.DATE_CREATED, ItemSortBy.SORT_NAME), true),
    TITLE(listOf(ItemSortBy.SORT_NAME), false),
    // Oldest first: a collection reads in release order
    YEAR(listOf(ItemSortBy.PRODUCTION_YEAR, ItemSortBy.SORT_NAME), false),
    RATING(listOf(ItemSortBy.COMMUNITY_RATING, ItemSortBy.SORT_NAME), true),
}

enum class LibraryFilter(val filters: List<ItemFilter>?) {
    ALL(null),
    UNWATCHED(listOf(ItemFilter.IS_UNPLAYED)),
    FAVORITES(listOf(ItemFilter.IS_FAVORITE)),
}

/** A studio as the filter offers it: its id for the request, its name for the button. */
data class StudioRef(val id: String, val name: String)

/**
 * What a library grid shows: the order (newest or A first unless [reverse]), the filter, and an
 * optional genre, studio or year. The three browse values combine, so a page can show one studio's
 * films from one decade.
 */
data class LibraryQuery(
    val sort: LibrarySort = LibrarySort.ADDED,
    val reverse: Boolean = false,
    val filter: LibraryFilter = LibraryFilter.ALL,
    val genre: String? = null,
    val studio: StudioRef? = null,
    val year: Int? = null,
) {
    val descending: Boolean get() = sort.newestFirst != reverse

    /** Whether a genre, studio or year narrows the grid. */
    val hasBrowse: Boolean get() = genre != null || studio != null || year != null

    /** One direction per sort key: only the main key flips, ties on the title always read A to Z. */
    val sortOrder: List<SortOrder>
        get() = sort.keys.indices.map { if (it == 0 && descending) SortOrder.DESCENDING else SortOrder.ASCENDING }
}

/** [sort] in its natural direction (oldest first by year, A to Z, newest added, best rated): picking a sort never inherits the last one's Reverse. */
fun LibraryQuery.withSort(sort: LibrarySort): LibraryQuery = copy(sort = sort, reverse = false)

/** How a picked sort is saved: "TITLE" or "YEAR:reverse". */
fun LibraryQuery.sortKey(): String = if (reverse) "${sort.name}:reverse" else sort.name

/** The query a saved sort stands for, with the default filter; null for nothing saved or a sort this version doesn't know. */
fun savedSort(raw: String?): LibraryQuery? {
    if (raw.isNullOrEmpty()) return null
    val sort = LibrarySort.entries.firstOrNull { it.name == raw.substringBefore(':') } ?: return null
    return LibraryQuery(sort = sort, reverse = raw.endsWith(":reverse"))
}

/** How a browse filter is saved: "genre=Drama&studio=<id>|<name>&year=2020"; null when none is set. */
fun LibraryQuery.browseKey(): String? {
    if (!hasBrowse) return null
    return buildList {
        genre?.let { add("genre=" + encode(it)) }
        studio?.let { add("studio=" + encode(it.id) + "|" + encode(it.name)) }
        year?.let { add("year=$it") }
    }.joinToString("&")
}

/** The browse filter a saved string stands for; null for nothing saved or a value this version can't read. */
fun savedBrowse(raw: String?): LibraryQuery? {
    if (raw.isNullOrEmpty()) return null
    val parts = raw.split('&').mapNotNull { part ->
        val at = part.indexOf('=')
        if (at <= 0) null else part.substring(0, at) to part.substring(at + 1)
    }.toMap()
    val genre = parts["genre"]?.let { runCatching { decode(it) }.getOrNull() }?.takeIf { it.isNotBlank() }
    val studio = parts["studio"]?.split('|', limit = 2)?.takeIf { it.size == 2 }?.let { (id, name) ->
        runCatching { StudioRef(decode(id), decode(name)) }.getOrNull()
    }?.takeIf { it.id.isNotBlank() && it.name.isNotBlank() }
    val year = parts["year"]?.toIntOrNull()
    if (genre == null && studio == null && year == null) return null
    return LibraryQuery(genre = genre, studio = studio, year = year)
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

private fun decode(value: String) = URLDecoder.decode(value, "UTF-8")

/** One page of a library, with the number of titles in all of it. */
data class LibraryPage(val items: List<MediaItem>, val total: Int)

/**
 * A bound on the sort name, as the server filters it: an ordinal comparison on the sort name, which
 * Jellyfin stores lowercased with articles stripped, so bounds are lowercase too.
 */
data class NameBound(val lessThan: String? = null, val orGreater: String? = null)

/**
 * The titles that come before the first one starting with [letter] ('#' for anything that is not a
 * letter), or null when that is none (the index is 0). The grid is sorted by title, so the count of
 * those titles is the position of the letter: no need to page through the library to find it.
 */
fun letterBound(letter: Char, descending: Boolean): NameBound? = when {
    letter == '#' -> if (descending) NameBound(orGreater = "a") else null
    // Z ends the alphabet: reversed, its titles come first
    descending && letter == 'Z' -> null
    descending -> NameBound(orGreater = (letter + 1).lowercase())
    else -> NameBound(lessThan = letter.lowercase())
}

internal fun libraryRequest(
    userId: UUID,
    types: List<BaseItemKind>,
    parentId: UUID?,
    query: LibraryQuery,
    startIndex: Int,
    limit: Int,
    bound: NameBound? = null,
) = GetItemsRequest(
    userId = userId,
    parentId = parentId,
    includeItemTypes = types,
    // A collection's own titles are its direct children; the whole library is searched flat
    recursive = parentId == null,
    sortBy = query.sort.keys,
    sortOrder = query.sortOrder,
    filters = query.filter.filters,
    genres = query.genre?.let { listOf(it) },
    studioIds = query.studio?.let { listOf(JellyfinSession.parseId(it.id)) },
    years = query.year?.let { listOf(it) },
    startIndex = startIndex,
    limit = limit,
    // Provider ids carry the TMDB id a grid card's preview clip is found by
    fields = listOf(ItemFields.OVERVIEW, ItemFields.PRIMARY_IMAGE_ASPECT_RATIO, ItemFields.PROVIDER_IDS),
    enableTotalRecordCount = true,
    nameLessThan = bound?.lessThan,
    nameStartsWithOrGreater = bound?.orGreater,
)

/**
 * The [limit] titles of [types] (all libraries, or the collection [parentId]) from [startIndex].
 * Screens collect on the main thread, so the response is decoded and mapped off it: a page of a
 * hundred titles is tens of milliseconds of work that would otherwise land in a frame.
 */
suspend fun JellyfinSession.libraryPage(types: List<BaseItemKind>, parentId: String?, query: LibraryQuery, startIndex: Int, limit: Int): LibraryPage =
    withContext(Dispatchers.Default) {
        val result = api.libraryApi.getItems(libraryRequest(userId, types, parentId?.let(JellyfinSession::parseId), query, startIndex, limit)).content
        LibraryPage(result.items.map { MediaItem.from(it, images) }, result.totalRecordCount)
    }

/**
 * The start index of every page of [pageSize] covering [total] titles, first page included:
 * the walk [libraryAll] makes. A page size that asks for nothing pages nothing.
 */
internal fun pageStarts(total: Int, pageSize: Int): List<Int> {
    require(pageSize > 0) { "pageSize must be positive" }
    if (total <= 0) return emptyList()
    return (0 until total step pageSize).toList()
}

/**
 * Every title of [types] (all libraries, or the collection [parentId]) under [query], page by
 * page in the query's own order — the list "Play all" starts from. Pages are fetched one at a
 * time, in order, so the list is the grid's list without titles repeating or shifting between
 * requests; the walk stops at the first page the server answers empty, whatever its total says.
 *
 * shortcut: the whole list is held in memory (a library of thousands is still just their items,
 * and the press that asks for it is rare); a windowed queue that pages on demand would need the
 * player to fetch mid-playback, which the queue exists to avoid.
 */
suspend fun JellyfinSession.libraryAll(
    types: List<BaseItemKind>,
    parentId: String?,
    query: LibraryQuery,
    pageSize: Int = PagedItems.PAGE_SIZE,
): List<MediaItem> {
    val first = libraryPage(types, parentId, query, 0, pageSize)
    val items = first.items.toMutableList()
    for (start in pageStarts(first.total, pageSize).drop(1)) {
        val page = libraryPage(types, parentId, query, start, pageSize)
        if (page.items.isEmpty()) break
        items += page.items
    }
    return items
}

/** Where the first title starting with [letter] sits in a title-sorted grid; one request, whatever the size of the library. */
suspend fun JellyfinSession.libraryLetterIndex(types: List<BaseItemKind>, parentId: String?, query: LibraryQuery, letter: Char): Int {
    val bound = letterBound(letter, query.descending) ?: return 0
    // One item is enough: only the total is read
    val request = libraryRequest(userId, types, parentId?.let(JellyfinSession::parseId), query, 0, 1, bound)
    return api.libraryApi.getItems(request).content.totalRecordCount
}

/** What a library's browse filter can offer: the genres, studios and years it holds. */
data class BrowseFilters(val genres: List<String>, val studios: List<StudioRef>, val years: List<Int>)

/**
 * The genres, studios and years of the library (or of the collection [parentId]), read together.
 * Years come newest first; a year with no title is not listed.
 */
suspend fun JellyfinSession.browseFilters(parentId: String?): BrowseFilters = withContext(Dispatchers.Default) {
    val parent = parentId?.let(JellyfinSession::parseId)
    coroutineScope {
        val genres = async {
            api.genreApi.getGenres(
                GetGenresRequest(
                    parentId = parent, userId = userId,
                    sortBy = listOf(ItemSortBy.SORT_NAME), enableTotalRecordCount = false,
                ),
            ).content.items.mapNotNull { it.name?.takeIf(String::isNotBlank) }
        }
        val studios = async {
            api.studioApi.getStudios(
                GetStudiosRequest(parentId = parent, userId = userId, enableTotalRecordCount = false),
            ).content.items.mapNotNull { dto -> dto.name?.takeIf(String::isNotBlank)?.let { StudioRef(dto.id.toString(), it) } }
        }
        val years = async {
            api.yearApi.getYears(
                GetYearsRequest(
                    parentId = parent, userId = userId,
                    sortBy = listOf(ItemSortBy.PRODUCTION_YEAR), sortOrder = listOf(SortOrder.DESCENDING),
                ),
            ).content.items.mapNotNull { it.productionYear ?: it.name?.toIntOrNull() }
        }
        BrowseFilters(genres.await(), studios.await(), years.await())
    }
}

/**
 * The current state of the titles [ids] (marks, progress, favorite), read as the profile's user in
 * chunks so the request line stays short. An id the account can't see is missing from the answer.
 */
suspend fun JellyfinSession.itemsByIds(ids: Collection<String>): Map<String, MediaItem> = withContext(Dispatchers.Default) {
    ids.distinct().chunked(IDS_CHUNK).flatMap { chunk ->
        api.libraryApi.getItems(
            GetItemsRequest(
                userId = userId,
                ids = chunk.map(JellyfinSession::parseId),
                // The fields the library grids ask for, so a card reads the same wherever it is drawn
                fields = listOf(ItemFields.OVERVIEW, ItemFields.PRIMARY_IMAGE_ASPECT_RATIO, ItemFields.PROVIDER_IDS),
            ),
        ).content.items.map { MediaItem.from(it, images) }
    }.associateBy { it.id }
}

private const val IDS_CHUNK = 100
