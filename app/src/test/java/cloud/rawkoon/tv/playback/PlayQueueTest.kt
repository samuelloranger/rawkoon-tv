package cloud.rawkoon.tv.playback

import cloud.rawkoon.tv.jellyfin.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayQueueTest {
    private val ids = listOf("a", "b", "c", "d", "e", "f", "g", "h")

    @Test
    fun `an ordered queue plays the ids in order and ends at the last one`() {
        val queue = PlayQueue(ids)
        assertEquals("a", queue.currentId)
        assertEquals(ids, queue.playSequence)
        assertEquals("b", queue.next())
        assertEquals("c", queue.next())
        assertEquals("b", queue.previous())
        assertEquals("c", queue.next())
        repeat(5) { queue.next() }
        assertEquals("h", queue.currentId)
        assertFalse(queue.hasNext)
        assertNull(queue.peekNext())
        // Stepping past the end changes nothing
        assertNull(queue.next())
        assertEquals("h", queue.currentId)
    }

    @Test
    fun `an ordered queue can start at a given id, idle ids repeating nothing`() {
        val queue = PlayQueue(ids, startId = "d")
        assertEquals("d", queue.currentId)
        assertEquals("e", queue.peekNext())
        assertEquals("c", queue.peekPrevious())
        assertEquals("c", queue.previous())
        assertEquals("d", queue.next())
    }

    @Test
    fun `a seeded shuffle is the same every time and holds each id once`() {
        val one = PlayQueue(ids, shuffled = true, seed = 42L)
        val two = PlayQueue(ids, shuffled = true, seed = 42L)
        assertEquals(one.playSequence, two.playSequence)
        assertEquals(ids.toSet(), one.playSequence.toSet())
        assertEquals(ids.size, one.playSequence.size)
        // Walking the round plays each id exactly once before any repeat
        val played = mutableListOf(one.currentId!!)
        repeat(ids.size - 1) { played += one.next()!! }
        assertEquals(ids.toSet(), played.toSet())
    }

    @Test
    fun `past the last shuffled item a new round begins, never opening with the item just played`() {
        val queue = PlayQueue(ids, shuffled = true, seed = 7L)
        val firstRound = queue.playSequence.toList()
        repeat(ids.size - 1) { queue.next() }
        assertEquals(firstRound.last(), queue.currentId)
        val opener = queue.peekNext()
        assertTrue(queue.hasNext)
        assertEquals(opener, queue.next())
        assertFalse(opener == firstRound.last())
        // Previous walks back across the boundary to the last item of the round before
        assertEquals(firstRound.last(), queue.previous())
        assertEquals(opener, queue.next())
        // The new lap is again a full permutation: two rounds hold each id twice, once per round
        repeat(ids.size - 1) { queue.next() }
        assertEquals(ids.toSet(), queue.playSequence.drop(ids.size).toSet())
    }

    @Test
    fun `previous at the start has nowhere to go, in either order`() {
        assertNull(PlayQueue(ids).previous())
        assertNull(PlayQueue(ids, shuffled = true, seed = 1L).previous())
        assertFalse(PlayQueue(ids).hasPrevious)
    }

    @Test
    fun `a one-item shuffle wraps onto itself, an empty queue is simply empty`() {
        val single = PlayQueue(listOf("only"), shuffled = true, seed = 3L)
        assertEquals("only", single.next())
        assertEquals("only", single.previous())

        val empty = PlayQueue(emptyList(), shuffled = true)
        assertTrue(empty.isEmpty)
        assertNull(empty.currentId)
        assertNull(empty.peekNext())
        assertNull(empty.next())
        assertNull(empty.previous())
        assertFalse(empty.remove("a"))
        assertFalse(empty.jumpTo("a"))
    }

    @Test
    fun `removing the current last item lands on the one before it, and nothing crashes`() {
        val queue = PlayQueue(ids, startId = "h")
        assertTrue(queue.remove("h"))
        assertEquals("g", queue.currentId)
        assertNull(queue.next())
        assertEquals("f", queue.previous())
        // Removing ahead of and behind the cursor keeps the current item where it was
        assertTrue(queue.remove("a"))
        assertEquals("f", queue.currentId)
        assertTrue(queue.remove("g"))
        assertEquals("f", queue.currentId)
        assertEquals("e", queue.peekPrevious())
        assertFalse(queue.remove("h"))
        // Removing everything empties the queue without a stale cursor
        ids.forEach(queue::remove)
        assertTrue(queue.isEmpty)
        assertNull(queue.currentId)
        assertNull(queue.next())
    }

    @Test
    fun `removing the current middle item lands on the one after it, ordered and shuffled`() {
        val ordered = PlayQueue(listOf("a", "b", "c"), startId = "b")
        assertTrue(ordered.remove("b"))
        assertEquals("c", ordered.currentId)
        assertEquals("a", ordered.peekPrevious())
        assertNull(ordered.peekNext())

        val shuffled = PlayQueue(ids, shuffled = true, seed = 7L)
        val lap = shuffled.playSequence.toList()
        val middle = lap[3]
        assertTrue(shuffled.jumpTo(middle))
        assertTrue(shuffled.remove(middle))
        assertEquals(lap[4], shuffled.currentId)
        assertEquals(lap[2], shuffled.peekPrevious())
        assertEquals(lap[5], shuffled.peekNext())
    }

    @Test
    fun `jumping lands in the round being played, and misses what the queue doesn't hold`() {
        val queue = PlayQueue(ids, shuffled = true, seed = 11L)
        val target = queue.playSequence[2]
        // Play two rounds in, then jump back to an item from the first lap: the nearest lap wins
        repeat(ids.size + 1) { queue.next() }
        assertTrue(queue.jumpTo(target))
        assertEquals(target, queue.currentId)
        assertTrue(queue.cursor >= ids.size)
        assertFalse(queue.jumpTo("elsewhere"))
    }

    @Test
    fun `duplicate ids collapse and an unknown start id falls back to the first play item`() {
        val queue = PlayQueue(listOf("a", "a", "b"), startId = "missing")
        assertEquals(listOf("a", "b"), queue.ids)
        assertEquals("a", queue.currentId)
        assertTrue("b" in queue)
        assertFalse("c" in queue)
    }

    @Test
    fun `the group queue ids are the play sequence from the cursor on, each id once`() {
        // What PlayerScreen hands SetNewQueue: the current title first, then everything after
        // it the server can advance to — not just the current title alone
        val ordered = PlayQueue(ids, startId = "c")
        assertEquals(listOf("c", "d", "e", "f", "g", "h"), ordered.groupQueueIds())
        ordered.next()
        assertEquals(listOf("d", "e", "f", "g", "h"), ordered.groupQueueIds())

        val shuffled = PlayQueue(ids, shuffled = true, seed = 7L)
        val lap = shuffled.playSequence.toList()
        assertTrue(shuffled.jumpTo(lap[3]))
        assertEquals(lap.drop(3), shuffled.groupQueueIds())
        // From a lap's last item the group queue is just that item (the next lap isn't dealt
        // yet); stepping into the new lap deals the rest of it, each id once
        repeat(ids.size - 4) { shuffled.next() }
        assertEquals(listOf(lap.last()), shuffled.groupQueueIds())
        shuffled.next()
        assertEquals(shuffled.playSequence.drop(shuffled.cursor).distinct(), shuffled.groupQueueIds())
        assertEquals(shuffled.currentId, shuffled.groupQueueIds().first())
        assertEquals(shuffled.groupQueueIds().size, shuffled.groupQueueIds().toSet().size)

        assertEquals(emptyList<String>(), PlayQueue(emptyList()).groupQueueIds())
    }

    private fun item(id: String, progress: Float? = null, played: Boolean = false) = MediaItem(
        id = id, kind = MediaItem.Kind.EPISODE, title = id, seriesName = "Show", episodeLabel = null, overview = "",
        year = null, runtimeMinutes = null, officialRating = null, communityRating = null, posterUrl = null,
        thumbUrl = null, backdropUrl = null, logoUrl = null, progress = progress, played = played,
    )

    @Test
    fun `a bundle starts at its start item and resolves every id in the queue`() {
        val items = listOf(item("a"), item("b"), item("c"))
        val bundle = buildPlayQueue(items, shuffled = false, startId = "b")!!
        assertEquals("b", bundle.startItem.id)
        assertEquals(items.map { it.id }.toSet(), bundle.itemsById.keys)
        assertEquals("c", bundle.itemsById[bundle.queue.next()]?.id)
        assertNull(buildPlayQueue(emptyList(), shuffled = true))
    }

    @Test
    fun `the resume point is the item in progress, else the first unwatched, else the first`() {
        assertEquals("b", resumeStartId(listOf(item("a", played = true), item("b", progress = 0.4f), item("c"))))
        assertEquals("b", resumeStartId(listOf(item("a", played = true), item("b"), item("c"))))
        assertEquals("a", resumeStartId(listOf(item("a", played = true), item("b", played = true))))
        assertNull(resumeStartId(emptyList()))
    }
}
