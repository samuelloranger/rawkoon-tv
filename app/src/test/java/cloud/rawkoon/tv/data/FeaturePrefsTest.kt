package cloud.rawkoon.tv.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeaturePrefsTest {
    @Test
    fun `auto matches any track`() = assertTrue(FeaturePrefs.audioMatches("auto", "jpn"))

    @Test
    fun `a two letter preference matches a three letter tag`() = assertTrue(FeaturePrefs.audioMatches("fr", "fre"))

    @Test
    fun `the terminology code matches too`() = assertTrue(FeaturePrefs.audioMatches("de", "deu"))

    @Test
    fun `a region suffix is ignored`() = assertTrue(FeaturePrefs.audioMatches("fr", "fr-CA"))

    @Test
    fun `another language does not match`() = assertFalse(FeaturePrefs.audioMatches("ja", "eng"))

    @Test
    fun `a missing tag never matches a preference`() = assertFalse(FeaturePrefs.audioMatches("fr", null))

    @Test
    fun `english names are not guessed`() = assertFalse(FeaturePrefs.audioMatches("fr", "french"))

    @Test
    fun `a channel key round-trips and an unknown one is stable`() {
        assertTrue(FeaturePrefs.Channel.of("beta") == FeaturePrefs.Channel.BETA)
        assertTrue(FeaturePrefs.Channel.of("nonsense") == FeaturePrefs.Channel.STABLE)
        assertTrue(FeaturePrefs.Channel.of(null) == FeaturePrefs.Channel.STABLE)
    }
}
