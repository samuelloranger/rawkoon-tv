package cloud.rawkoon.tv.playback

import cloud.rawkoon.tv.jellyfin.MediaItem
import kotlin.random.Random

/**
 * A list to play through in one go: [ids] in order, or shuffled with [seed], walked by
 * [next]/[previous] from a cursor over the play sequence. Pure bookkeeping over ids, so the
 * ordering rules are unit-testable apart from views and network; the player resolves an id to
 * its item through the map [buildPlayQueue] hands back beside the queue.
 *
 * Ordered, the sequence is the ids themselves and the end is the end: [next] there is null.
 * Shuffled, a round is a seeded permutation of the ids — no id repeats within a round — and
 * stepping past its last item appends the next round's permutation, whose first item is never
 * the one just played (when there is more than one): an item repeats only once the whole list
 * has gone by. [previous] walks the sequence back, across a round boundary included, so what
 * was just played is what previous returns to.
 */
class PlayQueue(
    ids: List<String>,
    val shuffled: Boolean = false,
    val seed: Long = 0L,
    startId: String? = null,
) {
    private val source = ids.distinct().toMutableList()
    private val sequence = mutableListOf<String>()
    private var round = 0

    /** Where the cursor sits in the play sequence; -1 when the queue is empty. */
    var cursor: Int = -1
        private set

    /** The ids there are to play, in source order; [remove] takes one out. */
    val ids: List<String> get() = source

    /** The play sequence so far: the source order, or one shuffled round per lap through it. */
    val playSequence: List<String> get() = sequence

    val isEmpty: Boolean get() = source.isEmpty()

    val currentId: String? get() = sequence.getOrNull(cursor)

    /** Whether [next] would play something: always in a shuffle, until the last item in order. */
    val hasNext: Boolean get() = peekNext() != null

    val hasPrevious: Boolean get() = cursor > 0

    init {
        if (source.isNotEmpty()) {
            sequence += if (shuffled) permutation(round = 0, previousLast = null) else source
            val at = startId?.let { sequence.indexOf(it) } ?: -1
            cursor = if (at >= 0) at else 0
        }
    }

    operator fun contains(id: String): Boolean = id in source

    /** The id [next] would play, without moving: peeking across a shuffle boundary already knows the next round's first item. */
    fun peekNext(): String? {
        if (source.isEmpty()) return null
        sequence.getOrNull(cursor + 1)?.let { return it }
        if (!shuffled) return null
        return permutation(round + 1, previousLast = sequence.lastOrNull()).firstOrNull()
    }

    /** The id [previous] would play, without moving. */
    fun peekPrevious(): String? = if (cursor > 0) sequence[cursor - 1] else null

    /**
     * The ids a SyncPlay group should be given as its playlist on a local start: the play
     * sequence from the cursor on, duplicates collapsed (a shuffled lap already appended
     * repeats the ids ahead). Starting with only the current title would leave the server
     * no next item to broadcast. Empty when the queue is empty.
     */
    fun groupQueueIds(): List<String> = if (cursor < 0) emptyList() else sequence.drop(cursor).distinct()

    /** Advances to the next id, appending a fresh shuffled round at a shuffle's end; null when an ordered queue is done. */
    fun next(): String? {
        peekNext() ?: return null
        if (cursor + 1 < sequence.size) {
            cursor++
        } else {
            sequence += permutation(round + 1, previousLast = sequence.lastOrNull())
            round++
            cursor++
        }
        return currentId
    }

    /** Steps back to the id played before this one; null at the start. */
    fun previous(): String? {
        if (cursor <= 0) return null
        cursor--
        return currentId
    }

    /**
     * Puts the cursor on [id]: the occurrence nearest where the cursor already is, so picking an
     * episode mid-queue lands in the round being played rather than the first lap. False when the
     * queue doesn't hold it.
     */
    fun jumpTo(id: String): Boolean {
        if (id !in source) return false
        val at = sequence.indices.minByOrNull { if (sequence[it] == id) kotlin.math.abs(it - cursor) else Int.MAX_VALUE }
        if (at == null || sequence[at] != id) return false
        cursor = at
        return true
    }

    /**
     * Takes [id] out of the queue, every lap through it. The cursor keeps its place: an item
     * after it becomes current, and taking the current last item steps back to the one before.
     * False when the queue didn't hold it.
     */
    fun remove(id: String): Boolean {
        if (!source.remove(id)) return false
        // Only laps through [id] before the cursor shift it: the item after a removed current takes its index
        val removedBeforeCursor = sequence.subList(0, cursor.coerceIn(0, sequence.size)).count { it == id }
        sequence.removeAll { it == id }
        cursor -= removedBeforeCursor
        if (sequence.isEmpty()) cursor = -1
        else if (cursor >= sequence.size) cursor = sequence.size - 1
        else if (cursor < 0) cursor = 0
        return true
    }

    /** One shuffled lap through the ids, seeded by [seed] and [round]; its first item never repeats [previousLast]. */
    private fun permutation(round: Int, previousLast: String?): List<String> {
        val ids = source.shuffled(Random(seed + round * ROUND_STEP))
        if (ids.size > 1 && ids.first() == previousLast) return listOf(ids[1], ids[0]) + ids.drop(2)
        return ids
    }

    private companion object {
        /** Spreads consecutive rounds' seeds far apart, so round two isn't round one's neighbour. */
        val ROUND_STEP = 0x9E3779B97F4A7C15UL.toLong()
    }
}

/** A queue and the items behind its ids, ready for the player: [startItem] is where it begins. */
data class PlayQueueBundle(val queue: PlayQueue, val itemsById: Map<String, MediaItem>, val startItem: MediaItem)

/**
 * The queue for [items] (ordered, or [shuffled] with [seed] — random unless a test says so),
 * starting at [startId] when given, else at the first item of the play order. Null when there
 * is nothing to play.
 */
fun buildPlayQueue(items: List<MediaItem>, shuffled: Boolean, startId: String? = null, seed: Long = Random.nextLong()): PlayQueueBundle? {
    val byId = items.distinctBy { it.id }.associateBy { it.id }
    if (byId.isEmpty()) return null
    val queue = PlayQueue(byId.keys.toList(), shuffled, seed, startId)
    val start = queue.currentId?.let(byId::get) ?: return null
    return PlayQueueBundle(queue, byId, start)
}

/**
 * Where playing a list of episodes or titles should begin: the one in progress, else the first
 * unwatched, else the first. Null for an empty list.
 */
fun resumeStartId(items: List<MediaItem>): String? =
    (items.firstOrNull { it.progress != null } ?: items.firstOrNull { !it.played } ?: items.firstOrNull())?.id
