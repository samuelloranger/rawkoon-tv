package cloud.rawkoon.tv.playback

import cloud.rawkoon.tv.jellyfin.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeOrderTest {
    private fun episode(id: String, number: Int?) = MediaItem(
        id = id, kind = MediaItem.Kind.EPISODE, title = id, seriesName = "Show", episodeLabel = null, overview = "",
        year = null, runtimeMinutes = null, officialRating = null, communityRating = null, posterUrl = null,
        thumbUrl = null, backdropUrl = null, logoUrl = null, progress = null, played = false, episodeNumber = number,
    )

    @Test
    fun `the previous episode follows episode numbers, whatever order the server sent`() {
        val episodes = listOf(episode("e3", 3), episode("e1", 1), episode("e2", 2), episode("e4", 4))
        assertEquals("e3", previousEpisodeIn(episodes, episode("e4", 4))?.id)
        assertEquals("e1", previousEpisodeIn(episodes, episode("e2", 2))?.id)
    }

    @Test
    fun `the first episode has nothing before it, and an episode outside the list has none either`() {
        val episodes = listOf(episode("e2", 2), episode("e1", 1))
        assertNull(previousEpisodeIn(episodes, episode("e1", 1)))
        assertNull(previousEpisodeIn(episodes, episode("e9", 9)))
    }

    @Test
    fun `without episode numbers the list order decides`() {
        val episodes = listOf(episode("a", null), episode("b", null), episode("c", null))
        assertEquals("b", previousEpisodeIn(episodes, episode("c", null))?.id)
        assertNull(previousEpisodeIn(episodes, episode("a", null)))
    }

    @Test
    fun `the last episode of a season is the highest numbered, not the last listed`() {
        assertEquals("e9", lastEpisodeIn(listOf(episode("e9", 9), episode("e2", 2), episode("e5", 5)))?.id)
        assertEquals("c", lastEpisodeIn(listOf(episode("a", null), episode("b", null), episode("c", null)))?.id)
        assertNull(lastEpisodeIn(emptyList()))
    }
}
