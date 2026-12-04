package cloud.rawkoon.tv.jellyfin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SuggestionsTest {
    private fun item(id: String, kind: MediaItem.Kind, seriesId: String? = null) = MediaItem(
        id = id, kind = kind, title = "Title $id", seriesName = null, episodeLabel = null, overview = "",
        year = null, runtimeMinutes = null, officialRating = null, communityRating = null, posterUrl = "https://jf/p/$id",
        thumbUrl = null, backdropUrl = null, logoUrl = null, progress = null, played = false, seriesId = seriesId,
    )

    @Test
    fun `the row keeps the server's order and has the home row's own id`() {
        val row = Suggestions.row(listOf(item("a", MediaItem.Kind.MOVIE), item("b", MediaItem.Kind.SERIES)), "Recommended")!!
        assertEquals("recommended", row.id)
        assertEquals("Recommended", row.title)
        assertEquals(false, row.landscape)
        assertEquals(listOf("a", "b"), row.items.map { it.id })
    }

    @Test
    fun `nothing to suggest leaves no row`() {
        assertNull(Suggestions.row(emptyList(), "Recommended"))
        assertNull(Suggestions.row(listOf(item("s", MediaItem.Kind.SEASON)), "Recommended"))
    }

    @Test
    fun `one card per show, whichever episode came first`() {
        val picked = Suggestions.pick(
            listOf(
                item("e1", MediaItem.Kind.EPISODE, seriesId = "show"),
                item("e2", MediaItem.Kind.EPISODE, seriesId = "show"),
                item("m", MediaItem.Kind.MOVIE),
                item("e3", MediaItem.Kind.EPISODE, seriesId = "other"),
            ),
        )
        assertEquals(listOf("e1", "m", "e3"), picked.map { it.id })
    }

    @Test
    fun `a show suggested twice keeps one card`() {
        assertEquals(listOf("a", "b"), Suggestions.pick(listOf(item("a", MediaItem.Kind.SERIES), item("a", MediaItem.Kind.SERIES), item("b", MediaItem.Kind.MOVIE))).map { it.id })
    }

    @Test
    fun `seasons and folders have no card`() {
        assertEquals(
            listOf("m"),
            Suggestions.pick(listOf(item("s", MediaItem.Kind.SEASON), item("f", MediaItem.Kind.OTHER), item("m", MediaItem.Kind.MOVIE))).map { it.id },
        )
    }

    @Test
    fun `the limit caps the row`() {
        val items = (1..30).map { item("m$it", MediaItem.Kind.MOVIE) }
        assertEquals(Suggestions.LIMIT, Suggestions.pick(items).size)
        assertEquals(3, Suggestions.pick(items, limit = 3).size)
    }
}
