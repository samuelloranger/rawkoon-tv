package cloud.rawkoon.tv.screens

import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.clips.ClipKey
import cloud.rawkoon.tv.jellyfin.ImageUrls
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.ui.Backdrop
import cloud.rawkoon.tv.ui.Card
import cloud.rawkoon.tv.ui.CardMenu
import cloud.rawkoon.tv.ui.Destination
import cloud.rawkoon.tv.ui.FlatView
import cloud.rawkoon.tv.ui.NavRail
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.applyClockSetting
import cloud.rawkoon.tv.ui.clock
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.fill
import cloud.rawkoon.tv.ui.isWithin
import cloud.rawkoon.tv.ui.noClip
import cloud.rawkoon.tv.ui.whileAttachedOnFocusChange

/**
 * A page of a profile's library: the backdrop, the page's own [content], and the nav rail over
 * it, which dims the page while open. Home, details and seasons all build on it.
 */
abstract class RailScreen(activity: MainActivity, val session: JellyfinSession, val active: Destination) : Screen(activity) {
    final override val view = object : FrameLayout(context) {
        /** Any touch outside the rail, gesture end or non-touch event ends its open-rail hand-off. */
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN && event.x >= context.dp(Tokens.RAIL_OPEN_W)) rail.onTouchOutside()
            if (action == MotionEvent.ACTION_SCROLL) rail.onNonTouch()
            val handled = super.dispatchTouchEvent(event)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) rail.onGestureEnded()
            return handled
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            rail.onNonTouch()
            return super.dispatchGenericMotionEvent(event)
        }
    }

    /** Every rail page shows its profile's library, so another app may control the TV through it. */
    override val remoteSession: JellyfinSession get() = session

    /** The backdrop and the page's content: what moves between rail pages, under a rail and a clock that stay put. */
    final override val stage = FrameLayout(context).noClip()
    protected val backdrop = Backdrop(context, app.images.disk)
    protected val content = FrameLayout(context).noClip()
    private val dim = FlatView(context).apply {
        setBackgroundColor(0x99000000.toInt())
        alpha = 0f
    }
    protected val rail = NavRail(
        context,
        session.profile.name,
        // Read from the store each time: the picture can arrive after the page was built
        { (app.profiles.get(session.profile.id) ?: session.profile).let { p -> p.avatarTag?.let { ImageUrls(p.jellyfinUrl).user(p.jellyfinUserId, it) } } },
        app.images,
        active,
        ::navigate,
    )

    private var lastContent: View? = null

    /** Adds [child] over the page, where it stays put as pages slide, and under the dim the open rail lays over them. */
    protected fun addOverPage(child: View, params: FrameLayout.LayoutParams) = view.addView(child, view.indexOfChild(dim), params)
    private val clockView = clock(context).apply { applyClockSetting() }

    init {
        stage.addView(backdrop, fill())
        stage.addView(content, fill())
        view.addView(stage, fill())
        view.addView(dim, fill())
        view.addView(rail, FrameLayout.LayoutParams(context.dp(Tokens.RAIL_OPEN_W), ViewGroup.LayoutParams.MATCH_PARENT))
        view.addView(clockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply {
            topMargin = context.dp(22)
            marginEnd = context.dp(32)
        })
        rail.onExit = { contentFocus() }
        content.whileAttachedOnFocusChange { now -> if (now != null && now.isWithin(content)) lastContent = now }
        rail.onOpenChanged = { open -> dim.animate().alpha(if (open) 1f else 0f).setDuration(Tokens.DRAWER_MS).setInterpolator(Tokens.settle).start() }
    }

    /**
     * A page left through the rail (another rail page opened) comes back to its content, not to
     * the rail entry that led away.
     */
    override fun focusToRemember(focused: View): View =
        if (focused.isWithin(rail)) contentFocus() ?: focused else focused

    /** Where focus goes when it leaves the rail: what the page had focused last. */
    open fun contentFocus(): View? = lastContent?.takeIf { it.isAttachedToWindow && it.isShown && it.isFocusable }

    /** Opens [destination] as its rail entry would, e.g. for a `rawkoon://` link. */
    fun go(destination: Destination) = navigate(destination)

    protected open fun navigate(destination: Destination) {
        when (destination) {
            Destination.PROFILE -> activity.popTo { it is ProfilesScreen }
            Destination.HOME -> if (this is HomeScreen) contentFocus()?.requestFocus() else activity.popTo { it is HomeScreen }
            Destination.SETTINGS -> activity.push(SettingsScreen(activity, session.profile.id))
            Destination.SEARCH -> open(destination) { SearchScreen(activity, session) }
            Destination.FAVORITES -> open(destination) { FavoritesScreen(activity, session) }
            Destination.DISCOVER -> open(destination) { DiscoverScreen(activity, session) }
            Destination.MOVIES, Destination.SHOWS, Destination.COLLECTIONS -> open(destination) { LibraryScreen(activity, session, destination) }
            Destination.SHELVES -> open(destination) { ShelvesScreen(activity, session) }
        }
    }

    /**
     * Opens a rail page. From home or a title page it goes on top; from another rail page it takes
     * that page's place, so moving between Movies, Search and the rest never piles up screens.
     */
    private fun open(destination: Destination, make: () -> RailScreen) {
        if (isRailPage && active == destination) {
            contentFocus()?.requestFocus() ?: rail.activeItem()?.requestFocus()
            return
        }
        if (isRailPage) activity.replace(make()) else activity.push(make())
    }

    /** True for the pages the rail itself opens (library, search, favorites, discover): each declares it. */
    protected open val isRailPage: Boolean get() = false

    private var clipJob: Job? = null
    private var clipItem: MediaItem? = null

    /** Forgets the pending clip lookup: the focused card is gone or the page is leaving. */
    protected fun cancelClip() {
        clipJob?.cancel()
        clipItem = null
        backdrop.playClip(null)
    }

    /** A key left focus where it was: its card's clip is wanted again, if focus is on the page's content. */
    override fun onClipRearm() {
        clipItem?.takeIf { content.hasFocus() }?.let(::previewClip)
    }

    override fun onPause() {
        // The card stays remembered, so the clip comes back with the app
        clipJob?.cancel()
        backdrop.playClip(null)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        onClipRearm()
    }

    /**
     * The focused [item]'s preview clip (null: none) plays in the backdrop once focus rests, when the
     * server offers clips and the setting is on. A season or episode needs its show's TMDB id, read once per show.
     */
    protected fun previewClip(item: MediaItem?) {
        clipJob?.cancel()
        clipItem = item
        val profile = app.profiles.get(session.profile.id) ?: session.profile
        if (item == null || !app.clips.wanted(profile)) return backdrop.playClip(null)
        val epoch = app.clips.epoch
        clipJob = scope.launch {
            val seriesTmdb = ClipKey.seriesToResolve(item)?.let { id ->
                try {
                    session.seriesTmdbId(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            // A stop since the lookup began (a key, the page leaving) voids it
            if (app.clips.epoch != epoch) return@launch
            backdrop.playClip(ClipKey.of(item, seriesTmdb)?.let { app.clips.request(profile, it) })
        }
    }

    /** A message's button: "Try again" with a [retry], else "Back to profiles" (retrying can't help when the session ended). */
    protected fun messageAction(retry: (() -> Unit)?): Pair<String, () -> Unit> =
        if (retry != null) string(R.string.try_again) to retry else string(R.string.back_to_profiles) to { activity.popTo { it is ProfilesScreen } }

    protected fun comingSoon() = Toast.makeText(context, R.string.coming_soon, Toast.LENGTH_SHORT).show()

    override fun onShown(first: Boolean) {
        super.onShown(first)
        clockView.applyClockSetting()
        if (!first) rail.refreshAvatar()
        // Back from a page above: the card that gets focus back wants its clip again
        if (!first) onClipRearm()
    }

    /** Every card's long-press and Menu menu on this page. */
    internal val cardMenus = CardMenus(this)

    override fun closePopup() = cardMenus.close()

    /**
     * A card's menu changed something on the server: [rawkoon] for "My list", else the item's
     * watched or favorite state. A page whose rows depend on it (home) refreshes them.
     */
    open fun onCardChanged(rawkoon: Boolean) {}

    /**
     * Gives this card the shared menu; [extras] are the page's own actions for its item, after the
     * shared ones. [onChanged] follows each change the menu makes to the card's item.
     */
    protected fun Card.withMenu(extras: (MediaItem) -> List<CardMenu.Entry> = { emptyList() }, onChanged: (Card) -> Unit = {}): Card = also { card ->
        cardMenus.attach(card, { card.item }, extras) { id, change ->
            if (card.item.id != id) return@attach
            card.update(change(card.item))
            onChanged(card)
        }
    }

    /** Back from the rail returns to the page; from the page it goes back a screen. */
    override fun onBack(): Boolean {
        if (rail.isOpen) {
            contentFocus()?.requestFocus()
            return true
        }
        return false
    }

    /** Opens what a card shows: a movie's or show's page, or an episode's season. */
    protected fun openItem(item: MediaItem) {
        when (item.kind) {
            MediaItem.Kind.MOVIE, MediaItem.Kind.SERIES ->
                activity.push(DetailsScreen(activity, session, item))
            MediaItem.Kind.EPISODE, MediaItem.Kind.SEASON -> {
                val series = item.seriesId ?: return comingSoon()
                activity.push(SeasonScreen(activity, session, series, item.seasonId, item.takeIf { it.kind == MediaItem.Kind.EPISODE }?.id))
            }
            else -> comingSoon()
        }
    }
}
