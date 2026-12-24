package cloud.rawkoon.tv.live

import android.util.Log
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.playback.RemoteCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.sockets.subscribe
import org.jellyfin.sdk.api.sockets.subscribeGeneralCommands
import org.jellyfin.sdk.api.sockets.subscribePlayStateCommands
import org.jellyfin.sdk.api.sockets.subscribeSyncPlayCommands
import org.jellyfin.sdk.model.api.LibraryChangedMessage
import org.jellyfin.sdk.model.api.PlayMessage
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.UserDataChangedMessage

/**
 * The one Jellyfin WebSocket the app keeps, for the profile on screen. The SDK opens the socket
 * when the first flow is collected, closes it when the last stops, and reconnects by itself while
 * collected, so this only collects and cancels: no reconnect loop of its own. [deliver] gets the
 * kinds of a burst of events, once, on the main thread; [deliverCommand] gets each remote command
 * straight away, with the session key it arrived for.
 *
 * Page events and remote commands are separate collectors: a command must not wait for the page
 * batch, and a page refresh must not turn into a command.
 */
class LiveUpdates(
    private val scope: CoroutineScope,
    deliver: (Set<LiveKind>) -> Unit,
    private val deliverCommand: (RemoteSessionKey, RemoteCommand) -> Unit,
) {
    private val feed = LiveFeed(scope, deliver)

    /** Where the socket flows are collected into channels: IO, never the delivery (main)
     * thread, so a busy delivery cannot starve the collectors parked on the SDK's flows. */
    private val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listening: Job? = null
    private var commands: Job? = null
    private var key: List<String>? = null

    /** Listens for [session]'s user; a no-op while it already does, a switch to the new one otherwise. */
    fun connect(session: JellyfinSession) {
        // The token too: signing in again as the same profile must not keep the old socket
        val next = listOf(session.profile.id, session.profile.jellyfinUrl, session.profile.jellyfinToken, session.userId.toString())
        if (key == next && listening?.isActive == true && commands?.isActive == true) return
        disconnect()
        key = next
        val sockets = session.api.webSocket
        val remoteKey = session.remoteKey()
        listening = scope.launch {
            try {
                merge(
                    sockets.subscribe<UserDataChangedMessage>().bufferedViaChannel(collectScope).filter { it.data.concerns(session.userId) }.map { LiveKind.USER_DATA },
                    sockets.subscribe<LibraryChangedMessage>().bufferedViaChannel(collectScope).filter { it.data.concernsLibrary() }.map { LiveKind.LIBRARY },
                    sockets.subscribe<SyncPlayGroupUpdateMessage>().bufferedViaChannel(collectScope).map { LiveKind.SYNCPLAY },
                ).collect(feed::post)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Pages still reload when shown; live updates are a bonus
                Log.w(TAG, "live updates stopped", e)
            }
        }
        commands = scope.launch {
            try {
                merge(
                    sockets.subscribePlayStateCommands(RemoteCapabilities.playstateCommands).bufferedViaChannel(collectScope),
                    sockets.subscribeGeneralCommands(RemoteCapabilities.generalCommands.toSet()).bufferedViaChannel(collectScope),
                    sockets.subscribe<PlayMessage>().bufferedViaChannel(collectScope),
                    sockets.subscribeSyncPlayCommands(SendCommandType.entries.toSet()).bufferedViaChannel(collectScope),
                    sockets.subscribe<SyncPlayGroupUpdateMessage>().bufferedViaChannel(collectScope),
                ).mapNotNull { it.toRemoteCommand() }.collect { deliverCommand(remoteKey, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A command lost with the socket costs one press; the socket reconnects on its own
                Log.w(TAG, "remote commands stopped", e)
            }
        }
    }

    fun disconnect() {
        listening?.cancel()
        listening = null
        commands?.cancel()
        commands = null
        // The channel producers on IO stop with the delivery jobs that consumed them
        collectScope.coroutineContext.cancelChildren()
        key = null
        feed.clear()
    }

    private companion object {
        const val TAG = "LiveUpdates"
    }
}

/**
 * Collects this flow in [collectScope] (IO in [LiveUpdates]) into an unlimited [Channel], and
 * re-emits it to whoever collects the result (main, in [LiveUpdates]) — so the collector parked
 * on the SDK's socket flows keeps draining even while delivery on main is busy.
 *
 * Why not Flow.buffer: the SDK (1.9.4) hands socket messages through a MutableStateFlow set from
 * the socket thread into a shareIn(replay = 0, extraBufferCapacity = 0, SUSPEND) SharedFlow.
 * Buffering that flow with buffer(UNLIMITED) still runs its producer coroutine in the
 * collector's context — on Dispatchers.Main.immediate in this app — so while delivery holds the
 * main thread (seeking the player, drawing), the producer starves, the SDK's emit suspends, its
 * StateFlow stops draining, and the socket thread's next setValue conflates (overwrites) a
 * message nobody consumed: a lost SyncPlay PlayQueueUpdate on a back-to-back PlayQueue +
 * StateUpdate pair. Collecting on IO instead keeps a producer parked on the socket flow
 * independent of main-thread delivery; trySend into the unlimited channel never blocks it.
 *
 * Residual, honestly: between the socket thread's setValue and the IO collector draining that
 * StateFlow there is still a window inside the SDK where a burst faster than IO scheduling plus
 * decode conflates messages away. No app-side collector can remove that window; what this
 * removes is the main-thread starvation that made it wide (delivery busy for whole frames).
 */
internal fun <T> Flow<T>.bufferedViaChannel(collectScope: CoroutineScope): Flow<T> {
    val channel = Channel<T>(Channel.UNLIMITED)
    collectScope.launch {
        try {
            collect { value -> channel.send(value) }
            channel.close()
        } catch (e: CancellationException) {
            channel.close()
            throw e
        } catch (e: Exception) {
            // The delivery collector sees the failure and logs it, as an unbuffered stop would
            channel.close(e)
        }
    }
    return flow {
        for (value in channel) emit(value)
    }
}
