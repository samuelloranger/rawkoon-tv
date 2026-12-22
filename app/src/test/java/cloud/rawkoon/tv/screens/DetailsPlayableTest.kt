package cloud.rawkoon.tv.screens

import cloud.rawkoon.tv.jellyfin.MediaItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsPlayableTest {

    @Test
    fun `a show with no episodes offers no play, whatever the metadata claims`() {
        // Harbor Watch: one season, zero episodes in the library, nothing to resume at
        assertFalse(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = 0, hasNextEpisode = false))
        // The count alone settles it, even if a stale next episode were still around
        assertFalse(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = 0, hasNextEpisode = true))
    }

    @Test
    fun `a show with episodes offers play, watched to the end included`() {
        // Quiet Ward: six episodes, the next unwatched one ready to resume at
        assertTrue(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = 6, hasNextEpisode = true))
        // The server omits the count: a resume point is enough to know there is an episode
        assertTrue(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = null, hasNextEpisode = true))
    }

    @Test
    fun `a show whose next episode is not known yet offers no play`() {
        // Before the first read, or after a failed one: no dead Play button meanwhile
        assertFalse(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = null, hasNextEpisode = false))
        assertFalse(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = 6, hasNextEpisode = false))
    }

    @Test
    fun `anything that is not a show plays itself`() {
        assertTrue(detailsPlayable(MediaItem.Kind.MOVIE, episodeCount = null, hasNextEpisode = false))
        assertTrue(detailsPlayable(MediaItem.Kind.MOVIE, episodeCount = 0, hasNextEpisode = false))
        assertTrue(detailsPlayable(MediaItem.Kind.OTHER, episodeCount = null, hasNextEpisode = false))
        assertTrue(detailsPlayable(MediaItem.Kind.EPISODE, episodeCount = null, hasNextEpisode = false))
    }

    @Test
    fun `a loaded show with episodes offers its queue even without a next episode`() {
        // The regression case: episodes exist but the resume-point read is empty (an empty
        // first season, a transient failure) — Play all / Shuffle played them before and
        // must keep doing so, while Play (no episode to start at) stays hidden
        assertTrue(detailsQueueable(MediaItem.Kind.SERIES, episodeCount = 6, loaded = true))
        assertFalse(detailsPlayable(MediaItem.Kind.SERIES, episodeCount = 6, hasNextEpisode = false))
        // The server omits the count: once loaded, the queue is offered all the same
        assertTrue(detailsQueueable(MediaItem.Kind.SERIES, episodeCount = null, loaded = true))
    }

    @Test
    fun `a loaded show with no episodes offers no queue`() {
        assertFalse(detailsQueueable(MediaItem.Kind.SERIES, episodeCount = 0, loaded = true))
    }

    @Test
    fun `a show offers no queue until the first read lands`() {
        // episodeCount null means unknown before the read, omitted only after it
        assertFalse(detailsQueueable(MediaItem.Kind.SERIES, episodeCount = null, loaded = false))
        assertFalse(detailsQueueable(MediaItem.Kind.SERIES, episodeCount = 6, loaded = false))
    }

    @Test
    fun `queue pills are for shows and collections only`() {
        assertTrue(detailsQueueable(MediaItem.Kind.OTHER, episodeCount = null, loaded = false))
        assertTrue(detailsQueueable(MediaItem.Kind.OTHER, episodeCount = 0, loaded = true))
        assertFalse(detailsQueueable(MediaItem.Kind.MOVIE, episodeCount = null, loaded = true))
        assertFalse(detailsQueueable(MediaItem.Kind.EPISODE, episodeCount = null, loaded = true))
    }
}
