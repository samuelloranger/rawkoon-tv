package cloud.rawkoon.tv.playback

import cloud.rawkoon.tv.jellyfin.MediaItem

/**
 * The episode just before [episode] among the [episodes] of its season, whatever order the server
 * returned them in. Episode numbers decide when they are there; without one, the list's own order
 * does. Null when nothing precedes [episode], or when the list doesn't hold it at all.
 */
internal fun previousEpisodeIn(episodes: List<MediaItem>, episode: MediaItem): MediaItem? {
    if (episodes.none { it.id == episode.id }) return null
    val number = episode.episodeNumber
    if (number == null) {
        val at = episodes.indexOfFirst { it.id == episode.id }
        return if (at > 0) episodes[at - 1] else null
    }
    // The current episode is in the list and numbered, so there is something to compare with
    return episodes.mapNotNull { candidate -> candidate.episodeNumber?.let { candidate to it } }
        .filter { (candidate, candidateNumber) -> candidate.id != episode.id && candidateNumber < number }
        .maxByOrNull { it.second }
        ?.first
}

/** The last episode of [episodes] in episode order: by number when there is one, by the list's order otherwise. */
internal fun lastEpisodeIn(episodes: List<MediaItem>): MediaItem? {
    val numbered = episodes.mapNotNull { candidate -> candidate.episodeNumber?.let { candidate to it } }
    return numbered.maxByOrNull { it.second }?.first ?: episodes.lastOrNull()
}
