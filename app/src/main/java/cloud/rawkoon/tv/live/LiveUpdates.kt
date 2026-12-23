package cloud.rawkoon.tv.live

import android.util.Log
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.playback.RemoteCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filter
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
                    sockets.subscribe<UserDataChangedMessage>().bufferedUnlimited().filter { it.data.concerns(session.userId) }.map { LiveKind.USER_DATA },
                    sockets.subscribe<LibraryChangedMessage>().bufferedUnlimited().filter { it.data.concernsLibrary() }.map { LiveKind.LIBRARY },
                    sockets.subscribe<SyncPlayGroupUpdateMessage>().bufferedUnlimited().map { LiveKind.SYNCPLAY },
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
                    sockets.subscribePlayStateCommands(RemoteCapabilities.playstateCommands).bufferedUnlimited(),
                    sockets.subscribeGeneralCommands(RemoteCapabilities.generalCommands.toSet()).bufferedUnlimited(),
                    sockets.subscribe<PlayMessage>().bufferedUnlimited(),
                    sockets.subscribeSyncPlayCommands(SendCommandType.entries.toSet()).bufferedUnlimited(),
                    sockets.subscribe<SyncPlayGroupUpdateMessage>().bufferedUnlimited(),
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
        key = null
        feed.clear()
    }

    private companion object {
        const val TAG = "LiveUpdates"
    }
}

/**
 * Queues upstream emissions without bound, so the collector parked on the SDK's shared socket flow
 * is never busy processing the previous message when the next arrives. The SDK shares its socket as
 * a replay-0 [kotlinx.coroutines.flow.SharedFlow] with no extra buffer: a collector that is still
 * handling one message (delivering a command can seek the player) is not parked to receive the
 * next, and a back-to-back pair such as SyncPlay PlayQueue + StateUpdate loses the first. Buffering
 * each subscription before the merge keeps a dedicated collector parked on the shared flow while
 * delivery runs on the main scope, in order.
 */
internal fun <T> Flow<T>.bufferedUnlimited(): Flow<T> = buffer(Channel.UNLIMITED)
