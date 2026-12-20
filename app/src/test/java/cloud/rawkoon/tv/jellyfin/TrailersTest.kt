package cloud.rawkoon.tv.jellyfin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrailersTest {
    private fun local(name: String) = Trailer(name, local = MediaItem(
        id = "t-$name", kind = MediaItem.Kind.OTHER, title = name, seriesName = null, episodeLabel = null, overview = "",
        year = null, runtimeMinutes = null, officialRating = null, communityRating = null, posterUrl = null, thumbUrl = null,
        backdropUrl = null, logoUrl = null, progress = null, played = false,
    ))

    @Test
    fun `a file in the library is chosen over a remote one`() {
        val remote = Trailer("Official Trailer", url = "https://www.youtube.com/watch?v=abc")
        assertEquals(local("Theatrical"), chooseTrailer(listOf(remote, local("Theatrical"))))
    }

    @Test
    fun `a trailer held as a media source of the title is chosen over a remote one`() {
        val remote = Trailer("Official Trailer", url = "https://www.youtube.com/watch?v=abc")
        val attached = Trailer("Movie.trailer", local = local("Movie").local, mediaSourceId = "t1")
        assertEquals(attached, chooseTrailer(listOf(remote, attached)))
    }

    @Test
    fun `without a local file the first remote one is chosen`() {
        val first = Trailer("Official Trailer", url = "https://www.youtube.com/watch?v=abc")
        val second = Trailer("Teaser", url = "https://www.youtube.com/watch?v=def")
        assertEquals(first, chooseTrailer(listOf(Trailer("No link"), first, second)))
    }

    @Test
    fun `a trailer with no link at all is never offered`() {
        assertNull(chooseTrailer(listOf(Trailer("Broken", url = null))))
        assertNull(chooseTrailer(listOf(Trailer("Broken", url = "  "))))
    }

    @Test
    fun `a title without trailers offers none`() {
        assertNull(chooseTrailer(emptyList()))
    }
}
