package cloud.rawkoon.tv.jellyfin

import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class LibraryQueriesTest {
    private val user = UUID.randomUUID()

    @Test
    fun `date added reads newest first and title reads A first, until reversed`() {
        assertTrue(LibraryQuery(LibrarySort.ADDED).descending)
        assertFalse(LibraryQuery(LibrarySort.TITLE).descending)
        assertFalse(LibraryQuery(LibrarySort.ADDED, reverse = true).descending)
        assertTrue(LibraryQuery(LibrarySort.TITLE, reverse = true).descending)
    }

    @Test
    fun `only the main sort key flips, ties on the title stay A to Z`() {
        assertEquals(listOf(SortOrder.ASCENDING, SortOrder.ASCENDING), LibraryQuery(LibrarySort.YEAR).sortOrder)
        assertEquals(listOf(SortOrder.DESCENDING, SortOrder.ASCENDING), LibraryQuery(LibrarySort.YEAR, reverse = true).sortOrder)
        assertEquals(listOf(SortOrder.ASCENDING), LibraryQuery(LibrarySort.TITLE).sortOrder)
    }

    @Test
    fun `date added breaks ties on the title, so bulk additions page stably`() {
        assertEquals(listOf(ItemSortBy.DATE_CREATED, ItemSortBy.SORT_NAME), LibrarySort.ADDED.keys)
        assertEquals(listOf(SortOrder.DESCENDING, SortOrder.ASCENDING), LibraryQuery(LibrarySort.ADDED).sortOrder)
    }

    @Test
    fun `the filters map to the server's`() {
        assertNull(LibraryFilter.ALL.filters)
        assertEquals(listOf(ItemFilter.IS_UNPLAYED), LibraryFilter.UNWATCHED.filters)
        assertEquals(listOf(ItemFilter.IS_FAVORITE), LibraryFilter.FAVORITES.filters)
    }

    @Test
    fun `a letter is the count of titles before it, counted from the other end when reversed`() {
        assertEquals(NameBound(lessThan = "m"), letterBound('M', descending = false))
        assertNull(letterBound('#', descending = false))
        assertEquals(NameBound(orGreater = "n"), letterBound('M', descending = true))
        assertEquals(NameBound(orGreater = "a"), letterBound('#', descending = true))
        // Reversed, Z leads the grid
        assertNull(letterBound('Z', descending = true))
    }

    @Test
    fun `a library request pages the whole library flat and a collection's children directly`() {
        val query = LibraryQuery(LibrarySort.TITLE, filter = LibraryFilter.FAVORITES)
        val library = libraryRequest(user, listOf(BaseItemKind.MOVIE), null, query, 200, 100)
        assertEquals(true, library.recursive)
        assertEquals(200, library.startIndex)
        assertEquals(100, library.limit)
        assertEquals(listOf(ItemSortBy.SORT_NAME), library.sortBy)
        assertEquals(listOf(ItemFilter.IS_FAVORITE), library.filters)
        assertEquals(true, library.enableTotalRecordCount)
        assertEquals(true, library.fields?.contains(ItemFields.PROVIDER_IDS))

        val collection = libraryRequest(user, listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES), UUID.randomUUID(), query, 0, 100, NameBound(lessThan = "C"))
        assertEquals(false, collection.recursive)
        assertEquals("C", collection.nameLessThan)
        assertNull(collection.nameStartsWithOrGreater)
    }

    @Test
    fun `a picked sort comes back as it was saved, with the default filter`() {
        val picked = LibraryQuery(sort = LibrarySort.YEAR, reverse = true, filter = LibraryFilter.UNWATCHED)
        assertEquals(LibraryQuery(sort = LibrarySort.YEAR, reverse = true), savedSort(picked.sortKey()))
        assertEquals(LibraryQuery(sort = LibrarySort.TITLE), savedSort(LibraryQuery(sort = LibrarySort.TITLE).sortKey()))
    }

    @Test
    fun `nothing saved or a sort this version doesn't know means the default`() {
        assertNull(savedSort(null))
        assertNull(savedSort(""))
        assertNull(savedSort("POPULARITY:reverse"))
    }

    @Test
    fun `picking a sort starts in its natural direction, whatever the last one was`() {
        val reversedTitle = LibraryQuery(sort = LibrarySort.TITLE, reverse = true, filter = LibraryFilter.UNWATCHED)
        val year = reversedTitle.withSort(LibrarySort.YEAR)
        assertEquals(LibraryQuery(sort = LibrarySort.YEAR, reverse = false, filter = LibraryFilter.UNWATCHED), year)
        // Year's natural direction is oldest first, as a collection reads in release order
        assertFalse(year.descending)
    }

    @Test
    fun `a genre, studio and year narrow the request`() {
        val studio = StudioRef(UUID.randomUUID().toString(), "A24")
        val query = LibraryQuery(genre = "Drama", studio = studio, year = 2024)
        val request = libraryRequest(user, listOf(BaseItemKind.MOVIE), null, query, 0, 100)
        assertEquals(listOf("Drama"), request.genres)
        assertEquals(listOf(UUID.fromString(studio.id)), request.studioIds)
        assertEquals(listOf(2024), request.years)
    }

    @Test
    fun `a browse filter survives its saved form, separators and all`() {
        val studio = StudioRef(UUID.randomUUID().toString(), "Studio | One & Two")
        val query = LibraryQuery(genre = "Sci-Fi & Fantasy", studio = studio, year = 1999)
        val saved = savedBrowse(query.browseKey())
        assertEquals("Sci-Fi & Fantasy", saved?.genre)
        assertEquals(studio, saved?.studio)
        assertEquals(1999, saved?.year)
    }

    @Test
    fun `a whole-list walk starts a page every pageSize titles, and nothing for an empty list`() {
        assertEquals(emptyList<Int>(), pageStarts(0, 100))
        assertEquals(listOf(0), pageStarts(1, 100))
        assertEquals(listOf(0), pageStarts(100, 100))
        assertEquals(listOf(0, 100), pageStarts(101, 100))
        assertEquals(listOf(0, 100, 200), pageStarts(250, 100))
        assertEquals(listOf(0, 3, 6, 9), pageStarts(10, 3))
    }

    @Test
    fun `no browse filter saves nothing and unreadable values read as none`() {
        assertNull(LibraryQuery().browseKey())
        assertNull(savedBrowse(null))
        assertNull(savedBrowse(""))
        assertNull(savedBrowse("genre=&studio=&year=x"))
        assertNull(savedBrowse("studio=not-a-uuid"))
    }
}
