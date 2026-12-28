package cloud.rawkoon.tv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import cloud.rawkoon.tv.data.Fetcher
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.jellyfin.InvalidJellyfinIdException
import cloud.rawkoon.tv.jellyfin.MediaWords
import cloud.rawkoon.tv.launcher.DeepLink
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.live.LiveUpdates
import cloud.rawkoon.tv.live.RawkoonLive
import cloud.rawkoon.tv.live.RawkoonLiveSession
import cloud.rawkoon.tv.live.RawkoonToast
import cloud.rawkoon.tv.live.RemoteCommand
import cloud.rawkoon.tv.live.RemotePlaySpec
import cloud.rawkoon.tv.live.RemoteSessionKey
import cloud.rawkoon.tv.live.remoteKey
import cloud.rawkoon.tv.live.remotePlaySpec
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.rawkoon.rawkoonEndpoint
import cloud.rawkoon.tv.screens.HomeScreen
import cloud.rawkoon.tv.screens.PinScreen
import cloud.rawkoon.tv.screens.PlayerScreen
import cloud.rawkoon.tv.screens.ProfilesScreen
import cloud.rawkoon.tv.screens.RailScreen
import cloud.rawkoon.tv.screens.ShelfScreen
import cloud.rawkoon.tv.screens.linkPage
import cloud.rawkoon.tv.ui.BitmapView
import cloud.rawkoon.tv.ui.KeyHold
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.dpf
import cloud.rawkoon.tv.ui.fill
import cloud.rawkoon.tv.update.Installer
import cloud.rawkoon.tv.update.UpdateCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The only activity. It holds a stack of [Screen]s: a new screen slides in over the one below,
 * which stays built (and hidden) until you come back to it.
 */
class MainActivity : Activity() {
    val app: App get() = application as App
    private lateinit var root: FrameLayout
    private val stack = ArrayList<Screen>()
    private val remoteKeys = RemoteKeyGuard()
    private val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val live = LiveUpdates(liveScope, ::deliverLive, ::deliverRemote)
    private val rawkoonLive = RawkoonLive(liveScope, ::deliverLive, ::toastLive)
    private var foreground = false

    /** A "Play on" being resolved: cancelled by the next one, a page change or the app leaving. */
    private var remotePlay: Job? = null

    /** When the app last left the screen, on the clock that keeps counting while the TV sleeps; 0 before the first time. */
    private var stoppedAt = 0L

    /** Whether the screen brought in last had a [Screen.stage]: the next one with one shares its chrome. */
    private var lastHadStage = false

    override fun attachBaseContext(base: Context) {
        val wrapped = Language.wrap(base)
        // Recreating after a language change wraps again: the media words follow it
        MediaWords.source = wrapped.resources
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        setContentView(root)
        // A recreation (language change) keeps the intent: only a real launch opens its link
        val link = if (savedInstanceState == null) DeepLink.from(intent) else null
        // "Who's watching?" on every launch; a plain launch (no card, not a recreation) may skip it
        push(ProfilesScreen(this, autoOpen = savedInstanceState == null && link == null))
        openLink(link)
    }

    /** A launcher card or a `rawkoon://` link while the app runs; any other intent leaves the screens as they are. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val link = DeepLink.from(intent) ?: return
        // Start from "Who's watching?" again, so a PIN or the home never lands on a stale stack
        resetTo(ProfilesScreen(this))
        openLink(link)
    }

    /**
     * Opens a link's page on top of its profile's home (the profile used last when the link names
     * none): straight away, or after the PIN for a profile that has one. "Who's watching?" stays
     * below it, and a profile that is gone leaves the normal launch.
     */
    private fun openLink(link: DeepLink?) {
        link ?: return
        val profile = link.profileId?.let { app.profiles.get(it) ?: return }
            ?: app.profiles.lastUsed() ?: return
        if (profile.hasPin) {
            push(PinScreen(this, PinScreen.Mode.Verify(profile)) { enter(profile, link) })
        } else {
            enter(profile, link)
        }
    }

    private fun enter(profile: Profile, link: DeepLink) {
        app.profiles.markUsed(profile.id)
        // A damaged stored sign-in must not take the launch down; the picker offers "Sign in again"
        val home = try {
            HomeScreen(this, app.profiles.get(profile.id) ?: profile)
        } catch (e: InvalidJellyfinIdException) {
            Toast.makeText(this, R.string.prof_damaged, Toast.LENGTH_LONG).show()
            resetTo(ProfilesScreen(this))
            return
        }
        resetTo(ProfilesScreen(this), home)
        when (link) {
            is DeepLink.Title -> push(linkPage(this, home.session, link.card.trusted(profile)))
            is DeepLink.Shelf -> push(ShelfScreen(this, home.session, link.shelfId, underShelves = false))
            is DeepLink.Page -> home.go(link.destination)
        }
    }

    fun push(screen: Screen) {
        stack.lastOrNull()?.let { it.onHidden(); hide(it, back = false, stageOnly = sharesChrome(it, screen)) }
        stack += screen
        show(screen, back = false)
        screen.onShown(first = true)
        syncLive()
    }

    /** Replaces the top screen, e.g. sign-in once it succeeded. */
    fun replace(screen: Screen) {
        stack.removeLastOrNull()?.let { hide(it, back = false, stageOnly = sharesChrome(it, screen)) { remove(it) } }
        push(screen)
    }

    /** Clears the stack down to [screen], e.g. a new profile's home on top of "Who's watching?". */
    fun resetTo(vararg screens: Screen) {
        stack.toList().forEach { remove(it) }
        stack.clear()
        // The screens that were up are gone: the new top has no chrome to keep, and comes in whole
        lastHadStage = false
        screens.forEachIndexed { i, s ->
            stack += s
            if (i == screens.lastIndex) {
                show(s, back = false)
                s.onShown(first = true)
            } else {
                root.addView(s.view, fill())
                s.view.visibility = View.GONE
                covered.cover(s)
            }
        }
        syncLive()
    }

    /** Goes back down the stack to the first screen (from the top) that matches, e.g. home from a details page. */
    fun popTo(match: (Screen) -> Boolean) {
        val target = stack.lastOrNull(match) ?: return
        if (stack.last() === target) return
        // Only the target is shown again: the screens above it are dropped without a visit, so none
        // of them reloads on the way out
        val dropped = ArrayList<Screen>()
        while (stack.last() !== target) dropped += stack.removeAt(stack.lastIndex)
        show(target, back = true)
        target.onShown(first = false)
        val top = dropped.removeAt(0)
        dropped.forEach { remove(it) }
        hide(top, back = true, stageOnly = sharesChrome(top, target)) { remove(top) }
        syncLive()
    }

    /**
     * Removes [screen] itself, wherever it sits: the top goes through the usual back move, a
     * covered screen (the player under the groups page) simply goes, leaving the page on top
     * and its socket untouched. A player closing itself must never pop whatever covers it.
     */
    fun closeScreen(screen: Screen) {
        val index = stack.indexOf(screen)
        if (index < 0) return
        if (index == stack.lastIndex) {
            pop()
            return
        }
        stack.removeAt(index)
        hide(screen, back = false, stageOnly = false) { remove(screen) }
    }

    fun pop() {
        if (stack.size <= 1) {
            finish()
            return
        }
        // removeAt, not removeLast: the Java 21 list method only exists on Android 15+
        val top = stack.removeAt(stack.lastIndex)
        val below = stack.last()
        // The page below takes focus back before the top one goes: removing a focused view first
        // would hand focus to whatever Android finds, and that can start things (a season tab loads)
        show(below, back = true)
        below.onShown(first = false)
        hide(top, back = true, stageOnly = sharesChrome(top, below)) { remove(top) }
        syncLive()
    }

    /**
     * The live connections follow the page on top: Jellyfin's socket for every page showing a
     * profile session (rail pages and the player, so another app can pause and seek), Rawkoon's two
     * streams (when the profile has a Rawkoon sign-in) on every rail page, so a "ready" toast reaches
     * any of them. All close on profiles, settings and in the background, so a profile switch or a
     * sign-out never leaves one behind.
     */
    private fun syncLive() {
        // A page change ends a Play on still resolving: it was asked for the page being left
        cancelRemotePlay()
        val top = stack.lastOrNull()?.takeIf { foreground }
        val jellyfin = top?.remoteSession
        if (jellyfin != null) live.connect(jellyfin) else live.disconnect()

        val page = (top as? RailScreen)?.takeIf { it.livePage != LivePage.OTHER }
        val rawkoon = page?.takeIf { it.livePage.followsRawkoon }?.let { rawkoonSession(it.session.profile) }
        if (rawkoon != null) rawkoonLive.connect(rawkoon) else rawkoonLive.disconnect()
    }

    /** Read from the store: linking the account changes the saved profile, not the page's copy. */
    private fun rawkoonSession(shown: Profile): RawkoonLiveSession? {
        val profile = app.profiles.get(shown.id) ?: shown
        val endpoint = profile.rawkoonEndpoint(this) ?: return null
        val api = profile.rawkoonDiscover(this) ?: return null
        // The session outlives this call (the same endpoint is not reconnected), so it keeps the id it learns
        var userId = profile.rawkoonUserId
        return RawkoonLiveSession(
            endpoint,
            requests = { api.requests() },
            userId = {
                userId ?: api.userId().ifBlank { null }?.also { id ->
                    userId = id
                    app.profiles.get(profile.id)?.let { app.profiles.save(it.copy(rawkoonUserId = id)) }
                }
            },
        )
    }

    private fun toastLive(toast: RawkoonToast) {
        if (!foreground) return
        val text = when (toast) {
            is RawkoonToast.Ready -> getString(R.string.rk_title_ready, toast.title)
            is RawkoonToast.Server -> toast.text
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun deliverLive(kinds: Set<LiveKind>) {
        // Shelves resolve against the library, so a library event drops every profile's index
        if (LiveKind.LIBRARY in kinds) (application as App).tmdbIndex.invalidate()
        val top = stack.lastOrNull() ?: return
        if (foreground && top.livePage.reactsToAny(kinds)) top.onLive(kinds)
    }

    /**
     * A remote command arrived for [key]. Only the page showing that session takes it: a command
     * read just before a profile or page switch must not land on the next page. A command from
     * another user is accepted on purpose, which is Jellyfin's admin "control another session"; the
     * server already targeted this TV's controller before sending it.
     */
    private fun deliverRemote(key: RemoteSessionKey, command: RemoteCommand) {
        if (!foreground) return
        val top = stack.lastOrNull() ?: return
        if (top.remoteSession?.remoteKey() != key) return
        when (command) {
            is RemoteCommand.Play -> command.request.remotePlaySpec()?.let(::playRemote)
            // SyncPlay commands drive the player wherever it sits in the stack: with the groups
            // page open over it, the top page would update the controller but drop the player
            // actions, and the hidden player would play on diverged. The top page still reloads
            // its group list from the SYNCPLAY live event this update also raises.
            is RemoteCommand.SyncPlayGroup, is RemoteCommand.SyncPlayCommand ->
                (stack.lastOrNull { it is PlayerScreen } ?: top).onRemoteCommand(command)
            else -> top.onRemoteCommand(command)
        }
    }

    /**
     * Jellyfin's "Play on": reads the one item asked for, then plays it in the player that is up or
     * opens the player on it. A request that changed its page or profile while the item was read is
     * dropped, and so is any request still waiting when the page changes.
     */
    private fun playRemote(spec: RemotePlaySpec) {
        cancelRemotePlay()
        val top = stack.lastOrNull() ?: return
        val session = top.remoteSession ?: return
        val key = session.remoteKey()
        remotePlay = liveScope.launch {
            val item = try {
                session.item(spec.itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, R.string.remote_play_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (stack.lastOrNull() !== top || top.remoteSession?.remoteKey() != key) return@launch
            // Cleared before the push/pop, whose syncLive would otherwise cancel this job as a page change
            remotePlay = null
            // A player already up — on top, or covered by the groups page — takes the item itself:
            // stacking a second player would leave the hidden one playing diverged behind it
            val existing = stack.lastOrNull { it is PlayerScreen && it.remoteSession?.remoteKey() == key } as? PlayerScreen
            if (existing != null) {
                if (existing !== top) popTo { it === existing }
                existing.playRemote(item, spec.startMs, spec.audioStreamIndex, spec.subtitleStreamIndex, spec.mediaSourceId)
            } else {
                push(PlayerScreen(this@MainActivity, session, item, spec.startMs, spec.audioStreamIndex, spec.subtitleStreamIndex, spec.mediaSourceId))
            }
        }
    }

    private fun cancelRemotePlay() {
        remotePlay?.cancel()
        remotePlay = null
    }

    /** The page on top, for a page handling a command that moves the stack (search, home). */
    fun topScreen(): Screen? = stack.lastOrNull()

    /**
     * Sends [keyCode] as if the TV's remote had pressed it, through the same key guards and page
     * handling: a remote Back closes a panel before it leaves the page, exactly as the TV's does.
     */
    fun pressKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        dispatchKeyEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, keyCode, 0))
    }

    /** A keyboard opened on the screen being left would otherwise stay up over the next one. */
    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    /**
     * Brings [screen] in: it fades in while sliding a little from the side it comes from, the right
     * for a page opened, the left for one gone back to, starting a moment into the fade of the page
     * it replaces ([hide]), so the two overlap. Coming from a page with the same chrome (one rail
     * page to another), only its [Screen.stage] moves and the rail stays still. What moves is one
     * layer, drawn once and then only moved and blended.
     */
    private fun show(screen: Screen, back: Boolean) {
        hideKeyboard()
        val view = screen.view
        if (view.parent == null) root.addView(view, fill())
        forEachArt(view) { it.restore() }
        // A page coming back takes focus again, even one that was still leaving
        leaving.remove(screen)
        covered.uncover(screen)
        view.visibility = View.VISIBLE
        val stage = screen.stage
        // Either part may have been left halfway by an entrance or an exit cut short
        listOfNotNull(view, stage).forEach {
            it.animate().cancel()
            it.alpha = 1f
            it.translationX = 0f
        }
        val moving = stage?.takeIf { lastHadStage } ?: view
        lastHadStage = stage != null
        moving.alpha = 0f
        val motion = moving.animate().alpha(1f).setStartDelay(Tokens.SCREEN_IN_DELAY_MS)
        if (screen.slides) {
            moving.translationX = dpf(Tokens.SCREEN_SHIFT) * if (back) -1 else 1
            motion.translationX(0f).setDuration(Tokens.SCREEN_SLIDE_MS).setInterpolator(Tokens.enter).withLayer()
        } else {
            motion.setDuration(Tokens.SCREEN_FADE_MS).setInterpolator(Tokens.ease)
        }
        motion.start()
        // The delay only belongs to this entrance, not to the view's next animation
        moving.animate().startDelay = 0
    }

    /** Pages fading out; destroyed with the activity if that comes first. */
    private val leaving = LinkedHashSet<Screen>()

    /** Every page under the top one, or on its way out, until it is shown again. */
    private val covered = CoveredPages<Screen>(
        { (it.view as ViewGroup).descendantFocusability },
        { screen, value -> (screen.view as ViewGroup).descendantFocusability = value },
        blocked = ViewGroup.FOCUS_BLOCK_DESCENDANTS,
    )

    /** True when [from] and [to] share the chrome over their stage (two rail pages): only the stages move. */
    private fun sharesChrome(from: Screen, to: Screen) = from.stage != null && to.stage != null

    /**
     * Takes [screen] off the top: it fades out while moving a little the way it leaves (left when
     * a page opens over it, right when going back), then goes, and [then] runs. The player cuts
     * instead: its video surface should not move. With [stageOnly] (the next page has the same
     * chrome) only the stage moves, under a rail that stays; otherwise the whole page moves.
     */
    private fun hide(screen: Screen, back: Boolean, stageOnly: Boolean, then: () -> Unit = {}) {
        // Already fading out (two moves within the fade): the first fade carries on
        if (screen in leaving) return then()
        val view = screen.view
        val moving = screen.stage?.takeIf { stageOnly } ?: view
        // From now on keys and late loads go to the page coming in, not to this one
        covered.cover(screen)
        val done = {
            leaving.remove(screen)
            view.visibility = View.GONE
            listOfNotNull(view, screen.stage).forEach {
                it.animate().cancel()
                it.alpha = 1f
                it.translationX = 0f
            }
            then()
        }
        if (!screen.slides || view.visibility != View.VISIBLE) return done()
        leaving += screen
        // An entrance still running may be on the other part: settle both before the exit starts
        listOfNotNull(view, screen.stage).forEach {
            it.animate().cancel()
            if (it !== moving) {
                it.alpha = 1f
                it.translationX = 0f
            }
        }
        moving.animate().alpha(0f).translationX(dpf(Tokens.SCREEN_OUT_SHIFT) * if (back) 1 else -1)
            .setStartDelay(0).setDuration(Tokens.SCREEN_OUT_MS).setInterpolator(Tokens.exit).withLayer()
            .withEndAction { if (screen in leaving) done() }.start()
    }

    private fun forEachArt(view: View, action: (BitmapView) -> Unit) {
        if (view is BitmapView) action(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) forEachArt(view.getChildAt(i), action)
    }

    private fun remove(screen: Screen) {
        // A page still fading out goes now: its fade's end action must not remove it a second time
        if (leaving.remove(screen)) listOfNotNull(screen.view, screen.stage).forEach { it.animate().cancel() }
        screen.destroy()
        root.removeView(screen.view)
        covered.forget(screen)
        watchRemoved(screen)
    }

    /**
     * Back is the remote's key: handled here on release, so it works the same on every Android
     * version without the back-callback APIs. TVs have no back gesture to preview.
     */
    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        KeyHold.track(event)
        if (event.action != KeyEvent.ACTION_DOWN || event.keyCode !in CLIP_STOP_KEYS) return dispatchScreenKey(event)
        // A key that may move focus ends a preview clip at once; the card that takes focus starts its own.
        // When focus did not move (a row's end, a key that did nothing) the same card asks again.
        val before = currentFocus
        (application as App).clips.stop()
        val handled = dispatchScreenKey(event)
        // Checked on the next frame: a grid that scrolls first moves focus after this key returns
        window.decorView.postOnAnimation { if (currentFocus === before) stack.lastOrNull()?.onClipRearm() }
        return handled
    }

    @SuppressLint("GestureBackNavigation") // The TV remote delivers Back as a key; the guards above are the point
    private fun dispatchScreenKey(event: KeyEvent): Boolean {
        val screen = stack.lastOrNull() ?: return super.dispatchKeyEvent(event)
        val guarded = event.keyCode == KeyEvent.KEYCODE_BACK ||
            event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (guarded && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) &&
            !remoteKeys.accepts(event.keyCode, event.action == KeyEvent.ACTION_DOWN, event.repeatCount, event.downTime, screen)) return true
        if (screen.onKey(event)) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && remoteKeys.backAllowed(event.eventTime) && !screen.closePopup() && screen.onBack() != true) pop()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Each return to the app (a launch, the TV waking, coming back from another app) asks for a
     * new release once the last check is old enough; the screen on top then shows what it found.
     */
    override fun onStart() {
        super.onStart()
        liveScope.launch { (application as App).let { it.clips.refresh(it.profiles.all()) } }
        if (Prefs.autoUpdateCheck(this)) UpdateCheck(this, Fetcher(this)).refreshAsync { if (!isDestroyed) stack.lastOrNull()?.onUpdateChecked() }
        if (isLongAbsence(stoppedAt, SystemClock.elapsedRealtime())) stack.lastOrNull()?.onLongAbsence()
    }

    override fun onPause() {
        // A key held as the app leaves sends its release elsewhere
        KeyHold.reset()
        foreground = false
        (application as App).clips.foreground = false
        Installer.appInFront = false
        syncLive()
        (application as App).clips.stop()
        stack.lastOrNull()?.onPause()
        super.onPause()
    }

    override fun onStop() {
        stoppedAt = SystemClock.elapsedRealtime()
        (application as App).clips.release()
        stack.lastOrNull()?.onStop()
        // Artwork comes back from the disk cache: the top page's on return, each page below when it is shown again
        stack.forEach { forEachArt(it.view) { art -> art.release() } }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        (application as App).clips.foreground = true
        Installer.openPending(this)
        syncLive()
        stack.lastOrNull()?.let { top -> forEachArt(top.view) { it.restore() } }
        stack.lastOrNull()?.onResume()
    }

    override fun onDestroy() {
        cancelRemotePlay()
        live.disconnect()
        rawkoonLive.disconnect()
        liveScope.cancel()
        val fading = leaving.toList()
        fading.forEach { screen -> listOfNotNull(screen.view, screen.stage).forEach { it.animate().cancel() } }
        leaving.clear()
        // A page fading out after a push is still on the stack too: destroy each once
        (stack + fading).distinct().forEach { it.destroy() }
        super.onDestroy()
    }

    private companion object {
        /** Keys that can move focus or navigate: the ones that end a preview clip. */
        val CLIP_STOP_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK,
        )
    }
}

/** How long the app stays away before its pages start over, as a new visit would. */
const val LONG_ABSENCE_MS = 30 * 60 * 1000L

/** True when the app left the screen at [stoppedAt] (0: never) at least [LONG_ABSENCE_MS] before [now]. */
internal fun isLongAbsence(stoppedAt: Long, now: Long): Boolean = stoppedAt > 0 && now - stoppedAt >= LONG_ABSENCE_MS
