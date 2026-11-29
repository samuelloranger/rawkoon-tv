package cloud.rawkoon.tv.launcher

import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WatchNextRulesTest {
    @Test
    fun `removing the published profile takes its rows down`() {
        assertTrue(forgetsOnRemove("a", "a"))
    }

    @Test
    fun `removing another profile or with nothing published leaves the rows`() {
        assertFalse(forgetsOnRemove("a", "b"))
        assertFalse(forgetsOnRemove(null, "b"))
    }

    @Test
    fun `401 and 403 are auth failures`() {
        assertTrue(InvalidStatusException(401, null).isAuthFailure())
        assertTrue(InvalidStatusException(403, null).isAuthFailure())
    }

    @Test
    fun `server and network errors are not auth failures`() {
        assertFalse(InvalidStatusException(500, null).isAuthFailure())
        assertFalse(InvalidStatusException(404, null).isAuthFailure())
        assertFalse(IOException("offline").isAuthFailure())
    }

    @Test
    fun `engagement is the real last play when known`() {
        assertEquals(5_000L, WatchNextEngagement.of(5_000L, 9_000L, now = 100_000L, index = 3))
    }

    @Test
    fun `engagement does not move between syncs for a known last play`() {
        assertEquals(WatchNextEngagement.of(5_000L, null, 100_000L, 0), WatchNextEngagement.of(5_000L, null, 900_000L, 0))
    }

    @Test
    fun `engagement steps back from now in order without a last play`() {
        assertEquals(100_000L, WatchNextEngagement.of(null, null, 100_000L, 0))
        assertEquals(100_000L - 2 * WatchNextEngagement.STEP_MS, WatchNextEngagement.of(null, null, 100_000L, 2))
    }

    @Test
    fun `a missing, zero or future last play falls back to stepping`() {
        assertEquals(100_000L, WatchNextEngagement.of(0L, null, 100_000L, 0))
        assertEquals(100_000L, WatchNextEngagement.of(200_000L, null, 100_000L, 0))
    }

    @Test
    fun `a kept row without a last play keeps its engagement`() {
        assertEquals(42_000L, WatchNextEngagement.of(null, 42_000L, now = 900_000L, index = 0))
    }

    @Test
    fun `an existing engagement of zero is replaced by stepping`() {
        assertEquals(100_000L, WatchNextEngagement.of(null, 0L, 100_000L, 0))
    }

    @Test
    fun `a known last play wins over the existing engagement`() {
        assertEquals(7_000L, WatchNextEngagement.of(7_000L, 42_000L, 100_000L, 0))
    }

    @Test
    fun `a refused session clears only its own or unowned rows`() {
        assertTrue(mayClearFor("a", "a"))
        assertTrue(mayClearFor(null, "a"))
        assertFalse(mayClearFor("b", "a"))
    }

    @Test
    fun `a profile gone from the store publishes nothing`() {
        assertTrue(shouldPublish(true))
        assertFalse(shouldPublish(false))
    }
}
