package cloud.rawkoon.tv.jellyfin

/**
 * The "Recommended" home row: what Jellyfin suggests for this account (`/Items/Suggestions`). The
 * server mixes movies, shows and episodes in its own order, so the row keeps the kinds the app can
 * open and folds a show's episodes to one card, then lets the page arrange it like any other row.
 */
object Suggestions {
    /** The row's id: stable, so the home rows setting can move or hide it like the built-in rows. */
    const val ROW_ID = "recommended"

    /** The most cards the row shows, whatever the home row limit says: suggestions past that are repeats. */
    const val LIMIT = 20

    /** The cards of [items], or null when nothing is left to show: the row is then simply absent. */
    fun row(items: List<MediaItem>, title: String, limit: Int = LIMIT): HomeRow? =
        pick(items, limit).takeIf { it.isNotEmpty() }?.let { HomeRow(ROW_ID, title, it, landscape = false) }

    /**
     * [items] worth a card, in the server's order, at most [limit] of them: movies and shows, and one
     * episode per show (a suggestion list often holds several), with nothing the server sent twice.
     */
    fun pick(items: List<MediaItem>, limit: Int = LIMIT): List<MediaItem> {
        val seen = HashSet<String>()
        return items.filter { item ->
            when (item.kind) {
                MediaItem.Kind.MOVIE, MediaItem.Kind.SERIES -> seen.add(item.id)
                MediaItem.Kind.EPISODE -> seen.add("show:" + (item.seriesId ?: item.id))
                // A season, a playlist or a folder has no card that opens from here
                else -> false
            }
        }.take(limit)
    }
}
