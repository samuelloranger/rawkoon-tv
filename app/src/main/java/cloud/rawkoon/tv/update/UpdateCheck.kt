package cloud.rawkoon.tv.update

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import cloud.rawkoon.tv.BuildConfig
import cloud.rawkoon.tv.data.FeaturePrefs
import cloud.rawkoon.tv.data.Fetcher
import cloud.rawkoon.tv.data.Prefs
import java.util.concurrent.Executors

/**
 * Asks GitHub for the latest release of the channel in force at most every few hours: the answer is
 * kept in preferences per channel, so a failed request changes nothing, a beta check never hides the
 * stable answer, and the settings read it offline. Only the real app updates itself: the `.next` test
 * builds have another package name, which an update could never replace.
 *
 * The stable channel asks `/releases/latest`, which GitHub only answers with a non-pre-release; the
 * beta channel asks the release list, where a pre-release can be the newest entry.
 */
class UpdateCheck(context: Context, private val fetcher: Fetcher) {
    private val context = context.applicationContext
    private val prefs = Prefs.of(context)
    private val installed = Versions.installed(context)

    /** The channel the app is on, read each time: Settings can change it while this object lives. */
    private val channel: FeaturePrefs.Channel get() = FeaturePrefs.releaseChannel(context)

    /** False in test builds, which neither check nor install. */
    val enabled: Boolean get() = BuildConfig.APPLICATION_ID == RELEASE_ID

    /** When the last check on this channel ran, in epoch millis; 0 before the first, which counts as due. */
    val checkedAt: Long get() = prefs.getLong(checkedKey(channel), 0L)

    /** True when the last check on this channel got no reply from GitHub, or one that is not a release answer. */
    val failed: Boolean get() = prefs.getBoolean(failedKey(channel), false)

    /**
     * Asks GitHub when the last check on the channel in force is [INTERVAL_MS] old, or at once when
     * [force] (the settings button). Blocking: use [refreshAsync] from the UI.
     */
    fun refresh(force: Boolean = false) {
        if (!enabled) return
        val wanted = channel
        val now = System.currentTimeMillis()
        if (!force && !isDue(now, checkedAt, failed)) return
        // Recorded before the request, so an unreachable GitHub is asked at most every RETRY_MS, not on every return to the app.
        prefs.edit().putLong(checkedKey(wanted), now).apply()
        val abis = Build.SUPPORTED_ABIS.toList()
        val text = fetcher.text(if (wanted == FeaturePrefs.Channel.BETA) LIST else LATEST)
        val release = text?.let {
            when (wanted) {
                FeaturePrefs.Channel.STABLE -> Release.fromGitHub(it, abis, allowPrerelease = false)
                // The list's first installable entry, pre-releases included. Its tag must still be
                // plain X.Y.Z: Versions parses nothing else, here as in the first app's updater.
                FeaturePrefs.Channel.BETA -> Release.fromGitHubList(it, abis, allowPrerelease = true)
            }
        }
        val readable = when (wanted) {
            FeaturePrefs.Channel.STABLE -> text != null && Release.isGitHubRelease(text)
            FeaturePrefs.Channel.BETA -> text != null && Release.isGitHubReleaseList(text)
        }
        prefs.edit().apply {
            // A readable reply with nothing to install (no asset, draft, or a pre-release on the stable
            // channel) is "no update"; no reply or a garbled one is retried
            putBoolean(failedKey(wanted), !readable)
            if (release != null) putString(releaseKey(wanted), release.serialize())
        }.apply()
    }

    /** [refresh] off the main thread; [onDone] then runs on the main thread. */
    fun refreshAsync(force: Boolean = false, onDone: () -> Unit = {}) {
        executor.execute {
            refresh(force)
            main.post(onDone)
        }
    }

    /** What the last check on this channel found, when it is newer than this build. No network. */
    fun pending(): Release? {
        if (!enabled) return null
        val release = prefs.getString(releaseKey(channel), null)?.let(Release::parse) ?: return null
        return release.takeIf { Versions.isNewer(it.version, installed) }
    }

    companion object {
        /**
         * Whether a check is due: [INTERVAL_MS] after the last one, or [RETRY_MS] after one that failed
         * (the network not back yet after the TV wakes). A clock that jumped backwards (no real-time
         * clock until the network time arrives) counts as due.
         */
        fun isDue(now: Long, checkedAt: Long, failed: Boolean): Boolean = now - checkedAt !in 0 until (if (failed) RETRY_MS else INTERVAL_MS)

        private const val RELEASE_ID = "cloud.rawkoon.tv"
        private const val LATEST = "https://api.github.com/repos/samuelloranger/rawkoon-tv/releases/latest"

        /** Newest first, so the beta channel sees a pre-release ahead of the last stable one. */
        private const val LIST = "https://api.github.com/repos/samuelloranger/rawkoon-tv/releases?per_page=20"
        private const val CHECKED_AT = "update:checkedAt"
        private const val FAILED = "update:failed"
        private const val LATEST_RELEASE = "update:latest"

        /**
         * The stable channel keeps the keys it used before channels existed, so an install that
         * upgrades keeps its pending release and its last check; beta has its own beside them.
         */
        private fun checkedKey(channel: FeaturePrefs.Channel) = CHECKED_AT + channelSuffix(channel)
        private fun failedKey(channel: FeaturePrefs.Channel) = FAILED + channelSuffix(channel)
        private fun releaseKey(channel: FeaturePrefs.Channel) = LATEST_RELEASE + channelSuffix(channel)
        private fun channelSuffix(channel: FeaturePrefs.Channel) = if (channel == FeaturePrefs.Channel.STABLE) "" else ":${channel.key}"

        /** Six hours: a release reaches a TV the same day, and GitHub's limit for anonymous requests is far off. */
        const val INTERVAL_MS = 6 * 60 * 60_000L
        const val RETRY_MS = 15 * 60_000L
        private val executor = Executors.newSingleThreadExecutor { Thread(it, "update-check") }
        private val main = Handler(Looper.getMainLooper())
    }
}
