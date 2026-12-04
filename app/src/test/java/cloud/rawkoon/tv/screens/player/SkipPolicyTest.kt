package cloud.rawkoon.tv.screens.player

import cloud.rawkoon.tv.data.SkipMode
import cloud.rawkoon.tv.playback.Segment
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipPolicyTest {
    private val intro = MediaSegmentType.INTRO
    private val credits = MediaSegmentType.OUTRO

    @Test
    fun `the button mode shows the button`() {
        assertEquals(SkipAction.SHOW_BUTTON, skipAction(intro, SkipMode.BUTTON, alreadySkipped = false, hasNext = false))
        assertEquals(SkipAction.SHOW_BUTTON, skipAction(credits, SkipMode.BUTTON, alreadySkipped = false, hasNext = true))
    }

    @Test
    fun `do nothing ignores the segment`() {
        assertEquals(SkipAction.NOTHING, skipAction(intro, SkipMode.NONE, alreadySkipped = false, hasNext = false))
    }

    @Test
    fun `automatic mode skips once, then falls back to the button`() {
        assertEquals(SkipAction.SKIP, skipAction(intro, SkipMode.AUTO, alreadySkipped = false, hasNext = true))
        assertEquals(SkipAction.SHOW_BUTTON, skipAction(intro, SkipMode.AUTO, alreadySkipped = true, hasNext = true))
    }

    @Test
    fun `automatic credits with a next episode go to the next episode, without one they are skipped`() {
        assertEquals(SkipAction.GO_TO_NEXT_EPISODE, skipAction(credits, SkipMode.AUTO, alreadySkipped = false, hasNext = true))
        assertEquals(SkipAction.SKIP, skipAction(credits, SkipMode.AUTO, alreadySkipped = false, hasNext = false))
    }

    @Test
    fun `a rewound resume point stops at the start`() {
        assertEquals(55_000L, rewoundStart(60_000, 5_000))
        assertEquals(0L, rewoundStart(2_000, 5_000))
        assertEquals(60_000L, rewoundStart(60_000, 0))
        // Not resuming: nothing to rewind from
        assertEquals(0L, rewoundStart(0, 5_000))
    }

    @Test
    fun `without a limit it never asks, whatever the count`() {
        val tracker = AutoplayTracker(limit = 0)
        repeat(10) { tracker.onAutoStarted() }
        assertFalse(tracker.shouldAsk)
    }

    @Test
    fun `it asks once the count reaches the limit`() {
        val tracker = AutoplayTracker(limit = 3)
        tracker.onAutoStarted()
        tracker.onAutoStarted()
        assertFalse(tracker.shouldAsk)
        tracker.onAutoStarted()
        assertTrue(tracker.shouldAsk)
    }

    @Test
    fun `a key press starts the count over`() {
        val tracker = AutoplayTracker(limit = 2)
        tracker.onAutoStarted()
        tracker.onAutoStarted()
        assertTrue(tracker.shouldAsk)
        tracker.onKey()
        assertEquals(0, tracker.count)
        assertFalse(tracker.shouldAsk)
    }

    @Test
    fun `the plan counts down, waits when autoplay is off, and asks when it is time`() {
        val tracker = AutoplayTracker(limit = 2)
        assertEquals(UpNextPlan(8, stillWatching = false), tracker.plan(autoplay = true, countdownSeconds = 8))
        assertEquals(UpNextPlan(null, stillWatching = false), tracker.plan(autoplay = false, countdownSeconds = 8))
        tracker.onAutoStarted()
        tracker.onAutoStarted()
        assertEquals(UpNextPlan(null, stillWatching = true), tracker.plan(autoplay = true, countdownSeconds = 8))
        assertEquals(UpNextPlan(null, stillWatching = true), tracker.plan(autoplay = false, countdownSeconds = 8))
    }

    private val outro = Segment(credits, startMs = 2_400_000, endMs = 2_700_000)

    @Test
    fun `leaving from the credits reports the end`() {
        assertEquals(2_700_000L, advanceStopPosition(2_450_000, 2_700_000, auto = false, upNextShown = false, segments = listOf(outro)))
    }

    @Test
    fun `the countdown and the up-next button report the end`() {
        assertEquals(2_700_000L, advanceStopPosition(2_450_000, 2_700_000, auto = true, upNextShown = false, segments = emptyList()))
        assertEquals(2_700_000L, advanceStopPosition(2_450_000, 2_700_000, auto = false, upNextShown = true, segments = emptyList()))
    }

    @Test
    fun `a manual jump mid-episode keeps the position`() {
        assertEquals(600_000L, advanceStopPosition(600_000, 2_700_000, auto = false, upNextShown = false, segments = listOf(outro)))
    }

    @Test
    fun `an unknown duration keeps the position`() {
        assertEquals(2_450_000L, advanceStopPosition(2_450_000, 0, auto = true, upNextShown = false, segments = listOf(outro)))
    }

    @Test
    fun `a skip stays inside a known duration`() {
        assertEquals(110_000L, seekTarget(100_000, 10_000, 600_000))
        assertEquals(90_000L, seekTarget(100_000, -10_000, 600_000))
        assertEquals(600_000L, seekTarget(595_000, 10_000, 600_000))
        assertEquals(0L, seekTarget(5_000, -10_000, 600_000))
    }

    @Test
    fun `without a duration a skip only stops at the start`() {
        // C.TIME_UNSET and a live stream's own "no duration" both read as a non-positive duration:
        // clamping against them would pin every skip to 0
        assertEquals(110_000L, seekTarget(100_000, 10_000, 0))
        assertEquals(40_000L, seekTarget(30_000, 10_000, 0))
        assertEquals(90_000L, seekTarget(100_000, -10_000, 0))
    }

    @Test
    fun `the end of an item reports its duration, the stream's, or the playhead`() {
        assertEquals(2_700_000L, endStopPosition(2_700_000, 2_690_000, streamDurationMs = null))
        assertEquals(2_700_000L, endStopPosition(0, 2_690_000, streamDurationMs = 2_700_000))
        assertEquals(2_690_000L, endStopPosition(0, 2_690_000, streamDurationMs = null))
        assertEquals(0L, endStopPosition(0, -5, streamDurationMs = 0))
    }
}
