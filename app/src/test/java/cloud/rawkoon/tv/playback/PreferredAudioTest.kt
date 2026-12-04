package cloud.rawkoon.tv.playback

import cloud.rawkoon.tv.data.FeaturePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferredAudioTest {
    private fun audio(index: Int, language: String?) = Track(index, "audio $index", language, "aac", external = false, delivery = null, url = null)

    private val tracks = listOf(
        audio(1, "eng"),
        audio(2, "fre"),
        audio(3, "jpn"),
        audio(4, null),
    )

    @Test
    fun `auto leaves the choice to the server`() {
        assertNull(preferredAudioIndex(FeaturePrefs.AUDIO_AUTO, tracks))
    }

    @Test
    fun `the preference picks the stream in that language`() {
        assertEquals(2, preferredAudioIndex("fr", tracks))
        assertEquals(3, preferredAudioIndex("ja", tracks))
        assertEquals(1, preferredAudioIndex("en", tracks))
    }

    @Test
    fun `a language the file does not carry leaves the server's choice`() {
        assertNull(preferredAudioIndex("de", tracks))
    }

    @Test
    fun `a track picked on the show wins over the preference`() {
        assertEquals(1, preferredAudioIndex("fr", tracks, rememberedIndex = 1))
        assertEquals(4, preferredAudioIndex("fr", tracks, rememberedIndex = 4))
    }

    @Test
    fun `a regional tag matches its language`() {
        val regional = listOf(audio(1, "eng"), audio(2, "fr-CA"))
        assertEquals(2, preferredAudioIndex("fr", regional))
    }

    @Test
    fun `an untagged track matches nothing`() {
        assertNull(preferredAudioIndex("fr", listOf(audio(1, null))))
    }
}
