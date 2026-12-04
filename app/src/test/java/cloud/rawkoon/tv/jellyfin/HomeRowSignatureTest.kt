package cloud.rawkoon.tv.jellyfin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** RowsPage keeps a row whose signature matched, so everything a row draws is in the signature. */
class HomeRowSignatureTest {
    private val item = MediaItem(
        id = "m1", kind = MediaItem.Kind.MOVIE, title = "Arrival", seriesName = null, episodeLabel = null,
        overview = "", year = 2016, runtimeMinutes = 116, officialRating = null, communityRating = null,
        posterUrl = "https://jf/p", thumbUrl = "https://jf/t", backdropUrl = null, logoUrl = "https://jf/l",
        progress = null, played = false,
    )

    private val row = HomeRow("latest:1", "Recently added", listOf(item), landscape = false)

    @Test
    fun `the same rows have the same signature`() {
        assertEquals(row.signature, row.copy().signature)
    }

    @Test
    fun `a new title or a different season's heading rebuilds the row`() {
        assertNotEquals(row.signature, row.copy(title = "Recently added in Movies").signature)
        assertNotEquals(row.signature, row.copy(items = listOf(item.copy(title = "Arrival (2016)"))).signature)
    }

    @Test
    fun `a row that changes shape rebuilds the row`() {
        assertNotEquals(row.signature, row.copy(landscape = true).signature)
    }

    @Test
    fun `new art or a new logo rebuilds the row`() {
        assertNotEquals(row.signature, row.copy(items = listOf(item.copy(posterUrl = "https://jf/p2"))).signature)
        assertNotEquals(row.signature, row.copy(items = listOf(item.copy(logoUrl = null))).signature)
    }
}
