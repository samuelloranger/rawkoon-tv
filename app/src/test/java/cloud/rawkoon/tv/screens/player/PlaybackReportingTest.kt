package cloud.rawkoon.tv.screens.player

import cloud.rawkoon.tv.screens.playbackReported
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReportingTest {
    @Test
    fun `a start that says nothing reports as its screen does`() {
        // The screen's own item and its track/quality restarts: a source trailer's screen
        // stays silent for its trailer, an ordinary screen reports
        assertTrue(playbackReported(null, screenReports = true))
        assertFalse(playbackReported(null, screenReports = false))
    }

    @Test
    fun `an item named over a silent screen reports as its own playback`() {
        // A remote "Play on" or a queue switch landing on a source trailer's screen: the new
        // item reports and loads its marks normally
        assertTrue(playbackReported(true, screenReports = false))
    }

    @Test
    fun `a start that says silent stays silent on a reporting screen`() {
        assertFalse(playbackReported(false, screenReports = true))
    }
}
