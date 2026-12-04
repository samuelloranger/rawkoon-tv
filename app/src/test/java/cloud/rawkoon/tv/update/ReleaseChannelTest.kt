package cloud.rawkoon.tv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The beta channel's release list: pre-releases accepted only when asked for, drafts never. */
class ReleaseChannelTest {
    private val arm64 = "RawkoonTV-arm64-v8a.apk"

    private fun asset(name: String, scheme: String = "https") =
        """{"name":"$name","size":10,"browser_download_url":"$scheme://github.com/samuelloranger/rawkoon-tv/releases/download/v3.2.0/$name"}"""

    private fun release(
        tag: String = "v3.2.0",
        draft: Boolean = false,
        prerelease: Boolean = false,
        names: List<String> = listOf(arm64, "$arm64.sha256", "RawkoonTV.apk", "RawkoonTV.apk.sha256"),
        scheme: String = "https",
    ) = """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"assets":[${names.joinToString(",") { asset(it, scheme) }}]}"""

    private fun list(vararg releases: String) = releases.joinToString(",", prefix = "[", postfix = "]")

    @Test
    fun `a pre-release is offered only when it is allowed`() {
        val text = release(tag = "v3.2.0", prerelease = true)
        assertNull(Release.fromGitHub(text, listOf("arm64-v8a")))
        assertNull(Release.fromGitHub(text, listOf("arm64-v8a"), allowPrerelease = false))
        assertEquals("3.2.0", Release.fromGitHub(text, listOf("arm64-v8a"), allowPrerelease = true)?.version)
    }

    @Test
    fun `a draft is never offered, even when pre-releases are`() {
        assertNull(Release.fromGitHub(release(draft = true), listOf("arm64-v8a"), allowPrerelease = true))
        assertNull(Release.fromGitHubList(list(list(release(draft = true))), listOf("arm64-v8a"), allowPrerelease = true))
    }

    @Test
    fun `a release without its checksum is skipped, in a list too`() {
        assertNull(Release.fromGitHub(release(names = listOf(arm64)), listOf("arm64-v8a"), allowPrerelease = true))
        val text = list(release(tag = "v3.2.0", names = listOf(arm64)), release(tag = "v3.1.0"))
        assertEquals("3.1.0", Release.fromGitHubList(text, listOf("arm64-v8a"), allowPrerelease = true)?.version)
    }

    @Test
    fun `the list takes the first installable release in GitHub's order`() {
        val prerelease = release(tag = "v3.3.0", prerelease = true)
        val stable = release(tag = "v3.2.0")
        val text = list(release(draft = true), release(tag = "v3.9.0", names = listOf("notes.txt")), prerelease, stable)
        assertEquals("3.3.0", Release.fromGitHubList(text, listOf("arm64-v8a"), allowPrerelease = true)?.version)
        assertEquals("3.2.0", Release.fromGitHubList(text, listOf("arm64-v8a"), allowPrerelease = false)?.version)
    }

    @Test
    fun `the ABI pick from a list is the one a single release makes`() {
        val names = listOf(arm64, "$arm64.sha256")
        val picked = Release.fromGitHubList(list(release(names = names)), listOf("arm64-v8a", "armeabi-v7a"), allowPrerelease = true)
        assertEquals(arm64, picked?.apkName)
        val fallback = Release.fromGitHubList(list(release()), listOf("mips"), allowPrerelease = true)
        assertEquals(Release.UNIVERSAL_APK, fallback?.apkName)
        assertTrue(fallback!!.checksumUrl.endsWith("RawkoonTV.apk.sha256"))
    }

    @Test
    fun `list downloads only ever come over https`() {
        assertNull(Release.fromGitHubList(list(release(scheme = "http")), listOf("arm64-v8a"), allowPrerelease = true))
        assertNotNull(Release.fromGitHubList(list(release()), listOf("arm64-v8a"), allowPrerelease = true))
    }

    @Test
    fun `only a JSON list counts as a releases answer`() {
        assertTrue(Release.isGitHubReleaseList("[]"))
        assertTrue(Release.isGitHubReleaseList(list(release())))
        assertFalse(Release.isGitHubReleaseList("{}"))
        assertFalse(Release.isGitHubReleaseList("""{"message":"API rate limit exceeded"}"""))
        assertFalse(Release.isGitHubReleaseList("<html>rate limited</html>"))
        assertNull(Release.fromGitHubList("not json", listOf("arm64-v8a"), allowPrerelease = true))
    }
}
