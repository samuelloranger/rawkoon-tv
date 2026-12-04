package cloud.rawkoon.tv.jellyfin

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ChapterInfo

/** Jellyfin's ticks per millisecond. The player and the reports use the same scale. */
private const val TICKS_PER_MS = 10_000L

/** A chapter of an item: where it starts, and what it is called when anything says so. */
data class Chapter(val startMs: Long, val name: String?)

/**
 * The item's chapters in order. Jellyfin reads them from the file's own tags (or a plugin), so
 * they are only there when the request asked for [org.jellyfin.sdk.model.api.ItemFields.CHAPTERS]
 * or the item came with them.
 */
fun chaptersOf(dto: BaseItemDto): List<Chapter> = chaptersFrom(dto.chapters.orEmpty())

/** [Chapter]s from Jellyfin's own list, in order, without a chapter whose position says nothing. */
internal fun chaptersFrom(chapters: List<ChapterInfo>): List<Chapter> = chapters
    .filter { it.startPositionTicks >= 0 }
    .map { Chapter(it.startPositionTicks / TICKS_PER_MS, it.name?.takeIf { name -> name.isNotBlank() }) }
    .sortedBy { it.startMs }

/**
 * The chapter [positionMs] plays, or -1 before the first one starts. A position in a gap before
 * the first chapter (some files start theirs late) belongs to no chapter.
 */
fun currentChapterIndex(chapters: List<Chapter>, positionMs: Long): Int =
    chapters.indexOfLast { it.startMs <= positionMs }

/**
 * Where the next chapter starts from [positionMs], or null on the last one. It is the next start
 * after the position, so a press right after a chapter began still moves on.
 */
fun nextChapterStart(chapters: List<Chapter>, positionMs: Long): Long? =
    chapters.firstOrNull { it.startMs > positionMs }?.startMs

/**
 * Where the previous chapter starts from [positionMs], or null in the first one. More than
 * [RESTART_MARGIN_MS] into a chapter, this restarts it, as every player's back-a-chapter does;
 * right after a start, it goes to the one before, so a press doesn't land where it already is.
 */
fun previousChapterStart(chapters: List<Chapter>, positionMs: Long): Long? {
    val current = currentChapterIndex(chapters, positionMs)
    if (current < 0) return null
    val chapter = chapters[current]
    if (positionMs - chapter.startMs > RESTART_MARGIN_MS) return chapter.startMs
    return chapters.getOrNull(current - 1)?.startMs
}

/** How far into a chapter a press of "previous chapter" restarts it instead of going back one. */
private const val RESTART_MARGIN_MS = 3_000L
