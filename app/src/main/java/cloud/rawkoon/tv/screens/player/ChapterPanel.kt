package cloud.rawkoon.tv.screens.player

import android.content.Context
import android.widget.FrameLayout
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.Chapter
import cloud.rawkoon.tv.jellyfin.currentChapterIndex
import cloud.rawkoon.tv.ui.ChoiceDialog

/**
 * The item's chapters over the playing video, as one panel of rows: the title, the chapter
 * playing as its subtitle, and the chapters in a column. OK on one seeks there and closes; Back
 * closes. Built on each open, since the chapters differ per item.
 */
class ChapterPanel(
    private val context: Context,
    private val root: FrameLayout,
    private val seek: (positionMs: Long) -> Unit,
    private val onClosed: () -> Unit,
) {
    private var dialog: ChoiceDialog? = null

    val isOpen: Boolean get() = dialog != null

    /** Opens on [title]'s [chapters], focused on [positionMs]'s; false (and nothing shown) when there are none. */
    fun open(title: String, chapters: List<Chapter>, positionMs: Long): Boolean {
        if (chapters.isEmpty()) return false
        val current = currentChapterIndex(chapters, positionMs)
        val subtitle = if (current < 0) {
            context.getString(R.string.player_chapter_before)
        } else {
            context.getString(R.string.player_chapter_playing, chapterLabel(current, chapters))
        }
        val choices = chapters.mapIndexed { index, chapter ->
            chapterLabel(index, chapters) to {
                // The panel has closed itself; this restores the controls and seeks in one step
                close()
                seek(chapter.startMs)
            }
        }
        dialog = ChoiceDialog(
            context,
            title,
            choices,
            selected = current.coerceAtLeast(0),
            subtitle = subtitle,
        ).also { it.open(root) }
        return true
    }

    fun close() {
        if (dialog == null) return
        dialog?.close()
        dialog = null
        onClosed()
    }

    /** "12:34 · The deal", or just the time for an unnamed chapter. */
    private fun chapterLabel(index: Int, chapters: List<Chapter>): String {
        val chapter = chapters.getOrNull(index) ?: return ""
        val time = formatTime(chapter.startMs)
        val name = chapter.name ?: context.getString(R.string.player_chapter_unnamed, index + 1)
        return context.getString(R.string.player_chapter_label, time, name)
    }
}
