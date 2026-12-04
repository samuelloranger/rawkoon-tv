package cloud.rawkoon.tv.update

import android.content.Context

/** Versions as the release tags and `versionName` write them: `4.8.4`, or `4.9.0-beta.2` for a pre-release. */
object Versions {
    /** Plain `X.Y.Z` core: `v1.2.3` or `1.2` as numbers; null for anything else, a pre-release suffix included. */
    fun parse(version: String): List<Int>? = parsed(version)?.takeIf { it.pre == null }?.core

    /**
     * True only when both parse and [candidate] is strictly newer, so `3.10.0` beats `3.2.0`.
     * A pre-release is newer than every earlier version and older than its own release: `4.9.0-beta.2`
     * beats `4.8.4` and `4.9.0-beta.1`, but not `4.9.0`.
     */
    fun isNewer(candidate: String, installed: String): Boolean {
        val a = parsed(candidate) ?: return false
        val b = parsed(installed) ?: return false
        val core = compare(a.core, b.core)
        if (core != 0) return core > 0
        return when {
            a.pre == null && b.pre == null -> false
            // The release itself beats its own pre-releases, and only them
            a.pre == null -> true
            b.pre == null -> false
            else -> comparePre(a.pre, b.pre) > 0
        }
    }

    fun installed(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** A version split into its numbers and its optional `alpha|beta|rc.N` suffix. */
    private data class Parsed(val core: List<Int>, val pre: Pre?)

    private data class Pre(val rank: Int, val ordinal: Int)

    /** A pre-release stage's rank: a release candidate is later than a beta, which is later than an alpha. */
    private fun rankOf(label: String) = when (label) {
        "alpha" -> 0
        "beta" -> 1
        "rc" -> 2
        else -> -1
    }

    private fun comparePre(a: Pre, b: Pre): Int = if (a.rank != b.rank) a.rank - b.rank else a.ordinal - b.ordinal

    private fun compare(a: List<Int>, b: List<Int>): Int =
        a.zip(b).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x - y } ?: 0

    private fun parsed(version: String): Parsed? {
        val text = version.trim().removePrefix("v")
        if (text.isEmpty()) return null
        val dash = text.indexOf('-')
        val core = if (dash < 0) text else text.substring(0, dash)
        val suffix = if (dash < 0) null else text.substring(dash + 1)
        val parts = core.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val numbers = parts.map { part ->
            if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
            part.toIntOrNull() ?: return null
        }
        val pre = suffix?.let { s ->
            val match = PRE_RELEASE.matchEntire(s.lowercase()) ?: return null
            val rank = rankOf(match.groupValues[1]).takeIf { it >= 0 } ?: return null
            Pre(rank, match.groupValues[2].toIntOrNull() ?: return null)
        }
        return Parsed(numbers + List(3 - numbers.size) { 0 }, pre)
    }

    private val PRE_RELEASE = Regex("^(alpha|beta|rc)\\.(\\d+)$")
}
