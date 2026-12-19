package cloud.rawkoon.tv.screens.player

import android.os.Handler
import androidx.media3.common.Player
import cloud.rawkoon.tv.App
import cloud.rawkoon.tv.playback.PlaybackService
import cloud.rawkoon.tv.playback.Stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.PlayMethod

/**
 * What the player tells Jellyfin: that a stream started, where it is every few seconds, and that
 * it stopped, so "Continue watching" picks up where you left. Owns the [stream] being reported.
 * [scope] is the screen's; stops go through [App.reportScope] instead, which outlives it.
 */
class ProgressReporter(
    private val service: PlaybackService,
    private val exo: Player,
    private val main: Handler,
    private val scope: CoroutineScope,
    private val app: App,
) {
    /** The stream playing now, or null between streams. */
    var stream: Stream? = null

    /**
     * Whether anything is reported at all. Off for a stream that is not its item's own playback —
     * a trailer held as a media source of the feature, whose start, progress and stop would
     * otherwise be written against the feature, resume point included. A transcode of such a
     * stream still gets ended on stop; nothing is reported for it.
     */
    var enabled = true

    /** True once the stream has played, and so has been reported as started. */
    var started = false
        private set

    /** True while a progress report is on its way: a burst of seeks posts one, not one per key. */
    private var reporting = false

    private val timer = object : Runnable {
        override fun run() {
            progress()
            main.postDelayed(this, REPORT_MS)
        }
    }

    /** A new item is loading: nothing has been reported for it yet. */
    fun reset() {
        started = false
    }

    /** Called when the player is ready; reports the start the first time, and returns true then. */
    fun onReady(): Boolean {
        val s = stream ?: return false
        if (started) return false
        started = true
        // Snapshot before launching: a report must carry the state it was made for, not a later one
        val position = exo.currentPosition
        val paused = !exo.playWhenReady
        if (enabled) {
            scope.launch { service.reportStart(s, position, paused) }
            main.removeCallbacks(timer)
            main.postDelayed(timer, REPORT_MS)
        }
        return true
    }

    fun progress() {
        val s = stream ?: return
        if (!enabled || !started || reporting) return
        reporting = true
        // A remote pause and the tick can race: the position and pause state are read together here
        val position = exo.currentPosition
        val paused = !exo.playWhenReady
        scope.launch {
            try {
                service.reportProgress(s, position, paused)
            } finally {
                // A later tick or command reports again with the state it sees then
                reporting = false
            }
        }
    }

    /**
     * Reports the stop of the current stream and forgets it. Every way a stream ends goes through
     * here: the report must outlive the screen's scope (leaving the screen cancels it), and a
     * transcode that never got to play still has to be ended on the server. The job is kept in
     * [App.pendingStop] for the page below to wait on. [failed] says the player gave up on the
     * stream rather than reaching a normal stop, and reaches Jellyfin as such.
     */
    fun stop(positionMs: Long, failed: Boolean = false) {
        val s = stream ?: return
        stream = null
        if (!enabled) {
            // Nothing is reported — the position belongs to whatever file was borrowed, not to
            // the item it would be written against — but a transcode of it still has to be ended
            if (s.method != PlayMethod.DIRECT_PLAY && s.playSessionId != null) {
                app.pendingStop = app.reportScope.launch { withContext(NonCancellable) { service.endTranscode(s) } }
            }
            return
        }
        if (started || failed || s.method != PlayMethod.DIRECT_PLAY) {
            app.pendingStop = app.reportScope.launch { withContext(NonCancellable) { service.reportStop(s, positionMs, failed) } }
        }
    }

    private companion object {
        const val REPORT_MS = 10_000L
    }
}
