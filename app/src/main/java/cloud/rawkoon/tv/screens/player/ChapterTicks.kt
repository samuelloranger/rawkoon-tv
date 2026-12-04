package cloud.rawkoon.tv.screens.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import cloud.rawkoon.tv.jellyfin.Chapter
import cloud.rawkoon.tv.ui.SeekBar
import cloud.rawkoon.tv.ui.dpf

/**
 * The chapter marks over the seek bar: a short line where each chapter starts, so the bar shows
 * where one begins. It lies on top of the bar, takes no focus and no touch, and draws nothing
 * until the item's chapters and its length are known.
 */
class ChapterTicks(context: Context, private val bar: SeekBar) : View(context) {
    /** The chapters of the item playing, in order. */
    var chapters: List<Chapter> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    private var durationMs = 0L

    /** A dark line under each mark, so it reads over the played (light) part of the bar too. */
    private val gap = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA201F1C.toInt()
        strokeWidth = context.dpf(3f)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        strokeWidth = context.dpf(1.5f)
    }
    private val half = context.dpf(7f)

    init {
        isFocusable = false
        isClickable = false
    }

    /** The bar redraws with a new duration; the marks' places follow it. */
    fun update(durationMs: Long) {
        if (durationMs == this.durationMs) return
        this.durationMs = durationMs
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (durationMs <= 0 || chapters.isEmpty()) return
        val cy = height / 2f
        for (chapter in chapters) {
            // The start of the item is where the bar's track already begins
            if (chapter.startMs <= 0 || chapter.startMs >= durationMs) continue
            val x = bar.xFor(chapter.startMs)
            canvas.drawLine(x, cy - half, x, cy + half, gap)
            canvas.drawLine(x, cy - half, x, cy + half, paint)
        }
    }
}
