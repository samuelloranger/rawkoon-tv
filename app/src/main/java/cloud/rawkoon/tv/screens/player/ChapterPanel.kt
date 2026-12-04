package cloud.rawkoon.tv.screens.player

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.Chapter
import cloud.rawkoon.tv.jellyfin.currentChapterIndex
import cloud.rawkoon.tv.ui.FlatView
import cloud.rawkoon.tv.ui.FocusParking
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.clock
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.fill
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip

/**
 * The item's chapters over the playing video, as the episodes panel is: the title, the chapter
 * playing, and the chapters in a column. OK on one seeks there and closes; Back closes. Built on
 * the first open, and its buttons rebuilt for each item, whose chapters differ.
 */
class ChapterPanel(
    private val context: Context,
    private val root: FrameLayout,
    private val seek: (positionMs: Long) -> Unit,
    private val onClosed: () -> Unit,
) {
    private val view = FrameLayout(context).noClip()
    private val heading = label(context, 24f, Tokens.textPrimary, Fonts.title(context))
    private val playing = label(context, 14f, Tokens.textSoft, Fonts.medium(context))
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }.noClip()
    private val parking = FocusParking(context)
    private var built = false
    private var buttons = listOf<PillButton>()

    val isOpen: Boolean get() = view.parent != null

    /** Opens on [title]'s [chapters], focused on [positionMs]'s; false (and nothing shown) when there are none. */
    fun open(title: String, chapters: List<Chapter>, positionMs: Long): Boolean {
        if (chapters.isEmpty()) return false
        if (!built) build()
        heading.text = title
        val current = currentChapterIndex(chapters, positionMs)
        playing.text = if (current < 0) {
            context.getString(R.string.player_chapter_before)
        } else {
            context.getString(R.string.player_chapter_playing, chapterLabel(current, chapters))
        }
        list.removeAllViews()
        buttons = chapters.mapIndexed { index, chapter ->
            val text = chapterLabel(index, chapters)
            PillButton(context, if (index == current) context.getString(R.string.choice_current, text) else text).apply {
                setOnClickListener {
                    close()
                    seek(chapter.startMs)
                }
            }.also { list.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        }
        root.addView(view, fill())
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(Tokens.SCREEN_FADE_MS).setInterpolator(Tokens.settle).start()
        // Focus waits on the panel until the buttons are attached, so no key reaches the player;
        // it then goes to the chapter playing, or the first one when the position precedes them all
        parking.isFocusable = true
        parking.requestFocus()
        view.post { (buttons.getOrNull(current.coerceAtLeast(0)) ?: buttons.firstOrNull())?.requestFocus() }
        return true
    }

    fun close() {
        if (!isOpen) return
        view.animate().cancel()
        root.removeView(view)
        parking.isFocusable = false
        onClosed()
    }

    private fun build() {
        built = true
        view.isClickable = true
        val scrim = Tokens.background and 0x00FFFFFF
        view.addView(FlatView(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(scrim or 0x66000000, scrim or 0xD6000000.toInt(), scrim or 0xF7000000.toInt()),
            )
        }, fill())
        view.addView(heading, at(48, 36, context.dp(700), ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(playing, at(48, 76, context.dp(700), ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(clock(context), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply {
            topMargin = context.dp(22)
            marginEnd = context.dp(32)
        })
        // The room around the column lets a focused pill's ring show without being clipped
        val room = context.dp(Tokens.RING_INSET)
        val scroll = ScrollView(context).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(room, room, room, room)
        }
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(scroll, FrameLayout.LayoutParams(context.dp(520), context.dp(LIST_H), Gravity.TOP).apply {
            leftMargin = context.dp(48 - Tokens.RING_INSET)
            topMargin = context.dp(120 - Tokens.RING_INSET)
        })
        view.addView(parking, FrameLayout.LayoutParams(1, 1))
    }

    /** "12:34 · The deal", or just the time for an unnamed chapter. */
    private fun chapterLabel(index: Int, chapters: List<Chapter>): String {
        val chapter = chapters.getOrNull(index) ?: return ""
        val time = formatTime(chapter.startMs)
        val name = chapter.name ?: context.getString(R.string.player_chapter_unnamed, index + 1)
        return context.getString(R.string.player_chapter_label, time, name)
    }

    private fun at(left: Int, top: Int, w: Int, h: Int) = FrameLayout.LayoutParams(w, h).apply {
        leftMargin = context.dp(left)
        topMargin = context.dp(top)
    }

    private companion object {
        /** The column's height: the chapter list scrolls inside it, up to the screen's bottom. */
        const val LIST_H = 360
    }
}
