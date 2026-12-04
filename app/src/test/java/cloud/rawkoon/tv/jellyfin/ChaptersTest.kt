package cloud.rawkoon.tv.jellyfin

import org.jellyfin.sdk.model.api.ChapterInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class ChaptersTest {
    private val EPOCH = LocalDateTime.of(1970, 1, 1, 0, 0)

    private val chapters = listOf(
        Chapter(0, "Opening"),
        Chapter(120_000, "The deal"),
        Chapter(600_000, null),
        Chapter(1_800_000, "Credits"),
    )

    @Test
    fun `the server's chapters keep their order and drop unnamed blanks`() {
        val mapped = chaptersFrom(
            listOf(
                ChapterInfo(1_800_000L * 10_000, "Credits", null, EPOCH, null),
                ChapterInfo(0L, "Opening", null, EPOCH, null),
                ChapterInfo(600_000L * 10_000, "  ", null, EPOCH, null),
            ),
        )
        assertEquals(listOf(Chapter(0, "Opening"), Chapter(600_000, null), Chapter(1_800_000, "Credits")), mapped)
    }

    @Test
    fun `the current chapter follows the playhead`() {
        assertEquals(-1, currentChapterIndex(chapters, -1))
        assertEquals(0, currentChapterIndex(chapters, 0))
        assertEquals(0, currentChapterIndex(chapters, 119_999))
        assertEquals(1, currentChapterIndex(chapters, 120_000))
        assertEquals(3, currentChapterIndex(chapters, 1_900_000))
    }

    @Test
    fun `the next chapter is the next start`() {
        assertEquals(120_000L, nextChapterStart(chapters, 0))
        assertEquals(120_000L, nextChapterStart(chapters, 119_999))
        assertEquals(600_000L, nextChapterStart(chapters, 120_000))
        assertNull(nextChapterStart(chapters, 1_800_000))
    }

    @Test
    fun `the previous chapter restarts the one playing, or goes back just after its start`() {
        // A few seconds into a chapter, a press goes back one; the one playing restarts later on
        assertEquals(120_000L, previousChapterStart(chapters, 600_000))
        assertEquals(120_000L, previousChapterStart(chapters, 603_000))
        assertEquals(600_000L, previousChapterStart(chapters, 700_000))
        assertNull(previousChapterStart(chapters, 1_000))
        assertNull(previousChapterStart(chapters, -1))
    }
}
