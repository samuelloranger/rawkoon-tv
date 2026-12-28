package cloud.rawkoon.tv

/**
 * Keeps pages that are not on top out of focus's reach. Android lets a view inside a hidden page
 * take focus, so a covered page whose rows land late would pull it there and leave the remote
 * with nowhere to go.
 */
internal class CoveredPages<P : Any>(private val read: (P) -> Int, private val write: (P, Int) -> Unit, private val blocked: Int) {
    private val before = HashMap<P, Int>()

    /** Safe to repeat: the value from before the first cover is the one restored. */
    fun cover(page: P) {
        before.getOrPut(page) { read(page) }
        write(page, blocked)
    }

    fun uncover(page: P) {
        before.remove(page)?.let { write(page, it) }
    }

    fun forget(page: P) {
        before.remove(page)
    }
}
