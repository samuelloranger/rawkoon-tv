package cloud.rawkoon.tv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrickplayPruneTest {
    private val now = 1_000_000_000L
    private val week = 7 * 24 * 3_600_000L

    private fun tile(name: String, ageMs: Long, bytes: Long) = CachedTile(name, now - ageMs, bytes)

    @Test
    fun `tiles untouched for a week go`() {
        val tiles = listOf(tile("old", week + 1, 1_000), tile("fresh", week - 1, 1_000))
        assertEquals(listOf("old"), tilesToPrune(tiles, now - week, budgetBytes = 1_000_000))
    }

    @Test
    fun `under the budget the recent tiles stay`() {
        val tiles = listOf(tile("a", 10, 1_000), tile("b", 20, 1_000))
        assertTrue(tilesToPrune(tiles, now - week, budgetBytes = 2_000).isEmpty())
    }

    @Test
    fun `over the budget the oldest go first, until it fits`() {
        val tiles = listOf(tile("newest", 1, 1_000), tile("oldest", 3, 1_000), tile("middle", 2, 1_000))
        assertEquals(listOf("oldest", "middle"), tilesToPrune(tiles, now - week, budgetBytes = 1_000))
    }

    @Test
    fun `the stale ones are dropped before the budget is worked out`() {
        val tiles = listOf(tile("old", week + 1, 5_000), tile("fresh", 1, 1_000))
        assertEquals(listOf("old"), tilesToPrune(tiles, now - week, budgetBytes = 1_000))
    }
}
