package cloud.rawkoon.tv.playback

import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackSwitchTest {
    private fun sub(index: Int, delivery: SubtitleDeliveryMethod, url: String? = null, codec: String = "srt") =
        Track(index, "sub $index", "eng", codec, delivery == SubtitleDeliveryMethod.EXTERNAL, delivery, url)

    private val subtitles = listOf(
        sub(2, SubtitleDeliveryMethod.EMBED),
        sub(3, SubtitleDeliveryMethod.EXTERNAL, "http://x/3.srt"),
        sub(4, SubtitleDeliveryMethod.EXTERNAL, "http://x/4.srt"),
        sub(5, SubtitleDeliveryMethod.EXTERNAL, null),
        sub(6, SubtitleDeliveryMethod.EXTERNAL, "http://x/6.pgs", codec = "pgssub"),
        sub(7, SubtitleDeliveryMethod.ENCODE),
    )

    private fun transcode(subtitleIndex: Int) = Stream(
        itemId = "i", mediaSourceId = "m", playSessionId = "p", url = "u", method = PlayMethod.TRANSCODE,
        audio = emptyList(), subtitles = subtitles, audioIndex = 1, subtitleIndex = subtitleIndex, durationMs = null,
    )

    @Test
    fun `a transcode switches to a side-loaded subtitle`() {
        assertTrue(canSwitchTracks(transcode(-1), 1, 3))
        assertTrue(canSwitchTracks(transcode(3), 1, 4))
    }

    @Test
    fun `a transcode asks the server for a subtitle it cannot side-load`() {
        assertFalse(canSwitchTracks(transcode(-1), 1, 2))
        assertFalse(canSwitchTracks(transcode(-1), 1, 5))
        assertFalse(canSwitchTracks(transcode(-1), 1, 6))
        assertFalse(canSwitchTracks(transcode(-1), 1, 7))
    }

    @Test
    fun `burned-in subtitles can only change through the server`() {
        assertFalse(canSwitchTracks(transcode(7), 1, 3))
        assertFalse(canSwitchTracks(transcode(7), 1, -1))
        assertTrue(canSwitchTracks(transcode(7), 1, 7))
    }

    @Test
    fun `a transcode keeps its audio`() {
        assertFalse(canSwitchTracks(transcode(-1), 2, 3))
        assertTrue(canSwitchTracks(transcode(3), 1, -1))
    }

    @Test
    fun `direct play switches anything but burned-in subtitles`() {
        val direct = transcode(-1).copy(method = PlayMethod.DIRECT_PLAY)
        assertTrue(canSwitchTracks(direct, 2, 2))
        assertTrue(canSwitchTracks(direct, 1, -1))
        assertFalse(canSwitchTracks(direct, 1, 7))
    }

    private fun directPlay(subtitleIndex: Int) = transcode(subtitleIndex).copy(method = PlayMethod.DIRECT_PLAY)

    @Test
    fun `direct play switches to embedded and side-loaded subtitles`() {
        assertTrue(canSwitchTracks(directPlay(-1), 1, 2))
        assertTrue(canSwitchTracks(directPlay(-1), 1, 3))
        assertTrue(canSwitchTracks(directPlay(3), 1, -1))
    }

    @Test
    fun `direct play asks the server for an external subtitle it cannot side-load`() {
        assertFalse(canSwitchTracks(directPlay(-1), 1, 5))
        assertFalse(canSwitchTracks(directPlay(-1), 1, 6))
    }

    @Test
    fun `an embedded subtitle counts the burned-in ones before it, as ExoPlayer lists them`() {
        // An ASS track the server would burn in, then an SRT one: ExoPlayer has a text group for each
        val file = listOf(sub(2, SubtitleDeliveryMethod.ENCODE, codec = "ass"), sub(3, SubtitleDeliveryMethod.EMBED), sub(4, SubtitleDeliveryMethod.EXTERNAL, "http://x/4.srt"))
        assertEquals(1, embeddedPosition(file, file[1]))
        assertEquals(0, embeddedPosition(file, file[0]))
    }

    private fun audio(index: Int, external: Boolean) = Track(index, "audio $index", "eng", "aac", external, null, null)

    private val audioTracks = listOf(audio(1, external = false), audio(2, external = true))

    @Test
    fun `direct play cannot switch to an external audio track by itself`() {
        // The file only holds the embedded one: the server has to build a stream carrying the other
        val direct = directPlay(-1).copy(audio = audioTracks, audioIndex = 1)
        assertTrue(canSwitchTracks(direct, 1, -1))
        assertFalse(canSwitchTracks(direct, 2, -1))
    }

    @Test
    fun `a direct play selects the embedded audio it was asked for, and no external one`() {
        assertEquals(1, localAudioIndex(directPlay(-1).copy(audio = audioTracks, audioIndex = 1)))
        assertNull(localAudioIndex(directPlay(-1).copy(audio = audioTracks, audioIndex = 2)))
        // A stream the server built carries the audio in its URL, whatever track it came from
        assertEquals(2, localAudioIndex(transcode(-1).copy(audio = audioTracks, audioIndex = 2)))
    }
}
