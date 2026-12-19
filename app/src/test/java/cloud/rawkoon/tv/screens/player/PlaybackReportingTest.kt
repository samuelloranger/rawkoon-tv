package cloud.rawkoon.tv.screens.player

import cloud.rawkoon.tv.screens.playbackReported
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReportingTest {
    @Test
    fun `a start that says nothing inherits the decision before it`() {
        // The screen's own item and its track/quality restarts: a source trailer's screen
        // stays silent for its trailer, an ordinary screen reports
        assertTrue(playbackReported(null, inherited = true))
        assertFalse(playbackReported(null, inherited = false))
    }

    @Test
    fun `an item named over a silent screen reports as its own playback`() {
        // A remote "Play on" or a queue switch landing on a source trailer's screen: the new
        // item reports and loads its marks normally
        assertTrue(playbackReported(true, inherited = false))
    }

    @Test
    fun `a start that says silent stays silent on a reporting screen`() {
        assertFalse(playbackReported(false, inherited = true))
    }

    @Test
    fun `the trailer screen then restart sequence carries each start's decision forward`() {
        // Each start settles the decision the next start inherits, as PlayerScreen carries it
        // in its currentReported field
        var current = playbackReported(null, inherited = false)
        assertFalse(current)
        // The trailer's own track restart says nothing: still silent
        current = playbackReported(null, inherited = current)
        assertFalse(current)
        // A remote Play-on names its item: reported from here on
        current = playbackReported(true, inherited = current)
        assertTrue(current)
        // Its track/quality restart and transcode fallback say nothing, but inherit reported
        current = playbackReported(null, inherited = current)
        assertTrue(current)
        current = playbackReported(null, inherited = current)
        assertTrue(current)
    }
}
