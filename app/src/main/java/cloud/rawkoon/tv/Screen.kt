package cloud.rawkoon.tv

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.live.RemoteCommand
import cloud.rawkoon.tv.screens.HomeScreen
import cloud.rawkoon.tv.screens.SearchScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.GeneralCommand
import org.jellyfin.sdk.model.api.GeneralCommandType

/**
 * One page of the app. Pages are plain views on a stack in [MainActivity]: the ones below stay
 * built but hidden, so going back restores them as they were, focus included.
 */
abstract class Screen(val activity: MainActivity) {
    val context: Context get() = activity
    val app: App get() = activity.app

    /** Cancelled when the screen leaves the stack. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Delayed work for the screen; dropped in [destroy]. */
    protected val mainHandler = Handler(Looper.getMainLooper())

    /** False once the screen is destroyed: image loads use it to skip work for a page that is gone. */
    @Volatile
    protected var alive = true
        private set

    abstract val view: View

    /** False for a page that only fades in, without sliding: the player, whose video surface should not move. */
    open val slides: Boolean get() = true

    /**
     * The part of [view] under chrome every page of its kind shares at the same spot (the rail and
     * the clock). Between two such pages only this part comes in, so the chrome stays still; null
     * when the page has none.
     */
    open val stage: View? get() = null

    /**
     * True once the page is on top and done coming in. Content landing before then appears as it
     * is: it arrives with the page, and motion of its own would redraw the page's layer every frame.
     */
    protected val isFullyShown: Boolean
        get() = view.isShown && listOfNotNull(view, stage).all { it.alpha == 1f && it.translationX == 0f }

    private var lastFocus: View? = null

    /** Called when the screen comes to the top, the first time and after going back to it. */
    open fun onShown(first: Boolean) {
        val previous = lastFocus
        if (!first && previous != null && previous.isAttachedToWindow && previous.requestFocus()) return
        focusDefault()
    }

    /** Puts focus where a fresh visit starts. */
    open fun focusDefault() {}

    open fun onHidden() {
        // A screen already hidden (replaced while below another) has no focus left to remember
        view.findFocus()?.let { lastFocus = focusToRemember(it) }
    }

    /** What to give focus back to when the screen returns, given what had it as the screen left. */
    protected open fun focusToRemember(focused: View): View = focused

    /** True when the screen handled Back itself; otherwise the stack pops it. */
    open fun onBack(): Boolean = false

    /** Closes a small panel over the page (a card's menu) when one is open; Back does this before [onBack]. */
    open fun closePopup(): Boolean = false

    /** Keys before the focused view sees them; true when consumed. */
    open fun onKey(event: KeyEvent): Boolean = false

    /** The app went to the background (Home pressed, another app opened), or came back. */
    open fun onPause() {}

    open fun onResume() {}

    /** A key that could have moved focus left it where it was: a preview clip it stopped may start again. */
    open fun onClipRearm() {}

    /** A background update check finished: a screen that offers updates shows what it found. */
    open fun onUpdateChecked() {}

    /** The app is no longer visible: Home pressed, another app in front, or the TV gone to sleep. Follows [onPause]. */
    open fun onStop() {}

    /** The app is back after a long time away ([LONG_ABSENCE_MS]): a page that keeps your place while you browse starts over. */
    open fun onLongAbsence() {}

    /** Which live events reload this page while it is on top; [LivePage.OTHER] opens no socket for it. */
    open val livePage: LivePage get() = LivePage.OTHER

    /**
     * The Jellyfin session this page shows, when another app may control the TV through it: a rail
     * page's profile session, the player's. Pages without one (profiles, settings) close the socket.
     */
    open val remoteSession: JellyfinSession? get() = null

    /**
     * Another app asked this TV to do something over Jellyfin's socket. The device-wide commands are
     * handled here, so volume, Home, search and Back work on every page; the player handles the rest.
     */
    open fun onRemoteCommand(command: RemoteCommand) {
        when (command) {
            is RemoteCommand.General -> onGeneralCommand(command.command)
            // Membership and playlist state live in the shared controller, whichever page is up;
            // the player (which knows its position) handles these itself before reaching here.
            is RemoteCommand.SyncPlayGroup -> app.syncPlay.onGroupUpdate(command.update, System.currentTimeMillis())
            is RemoteCommand.SyncPlayCommand -> app.syncPlay.onCommand(command.command, System.currentTimeMillis())
            else -> {}
        }
    }

    /** The keys a remote can press on any page; sent by another Jellyfin app, not by the TV remote. */
    protected open fun onGeneralCommand(command: GeneralCommand) {
        when (command.name) {
            GeneralCommandType.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
            GeneralCommandType.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
            GeneralCommandType.MUTE -> adjustVolume(AudioManager.ADJUST_MUTE)
            GeneralCommandType.UNMUTE -> adjustVolume(AudioManager.ADJUST_UNMUTE)
            GeneralCommandType.TOGGLE_MUTE -> adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
            GeneralCommandType.DISPLAY_MESSAGE -> showRemoteMessage(command.arguments)
            GeneralCommandType.GO_HOME -> activity.popTo { it is HomeScreen }
            GeneralCommandType.GO_TO_SEARCH -> goToSearch()
            GeneralCommandType.SELECT -> activity.pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
            GeneralCommandType.BACK -> activity.pressKey(KeyEvent.KEYCODE_BACK)
            else -> {}
        }
    }

    private fun adjustVolume(direction: Int) {
        activity.getSystemService(AudioManager::class.java)
            ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    /** Jellyfin's "display a message": a toast, since the TV has nowhere else to put a timed notice. */
    private fun showRemoteMessage(arguments: Map<String, String>?) {
        fun value(name: String) = arguments?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }
        val text = value("Text") ?: return
        val header = value("Header")
        Toast.makeText(context, if (header == null) text else "$header\n$text", Toast.LENGTH_LONG).show()
    }

    /** Search: the page already open keeps its query and takes the field again, else search opens over home. */
    private fun goToSearch() {
        val jellyfin = remoteSession ?: return
        val top = activity.topScreen()
        if (top is SearchScreen) {
            top.focusDefault()
            return
        }
        activity.popTo { it is HomeScreen }
        activity.push(SearchScreen(activity, jellyfin))
    }

    /** The server pushed [kinds] while this page is on top: refresh in place, without moving focus. */
    open fun onLive(kinds: Set<LiveKind>) {}

    open fun destroy() {
        alive = false
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
    }

    /**
     * Launches a page load in [scope]. Its children run in a scope of their own, so one that fails
     * lands in [onError] (a toast by default) instead of cancelling the screen's scope and reaching
     * the uncaught handler. Cancellation is never an error.
     */
    protected fun launchLoading(onError: (Exception) -> Unit = { toastPageError() }, block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        try {
            coroutineScope(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        }
    }

    protected fun toastPageError() = Toast.makeText(context, R.string.page_error, Toast.LENGTH_LONG).show()

    fun string(id: Int, vararg args: Any): String = activity.getString(id, *args)
}
