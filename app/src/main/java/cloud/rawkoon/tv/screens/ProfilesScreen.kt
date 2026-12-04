package cloud.rawkoon.tv.screens

import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.data.PinThrottle
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.data.profileToAutoOpen
import cloud.rawkoon.tv.jellyfin.InvalidJellyfinIdException
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.JellyfinSdk
import cloud.rawkoon.tv.ui.ChoiceDialog
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.MenuDialog
import cloud.rawkoon.tv.ui.PanelDialog
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.ProfileTile
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.applyClockSetting
import cloud.rawkoon.tv.ui.clock
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.label
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.extensions.userApi

/**
 * "Who's watching?", the first screen on every launch. One tile per saved profile, in the order
 * they were placed, the one used last already focused, then "Add". In manage mode, picking a
 * profile offers to rename it, change its avatar, move it, set or clear its PIN, change its server
 * or sign it out. [autoOpen] is for an app launch: with "Skip Who's watching?" on, the only
 * profile opens straight away.
 */
class ProfilesScreen(activity: MainActivity, private val autoOpen: Boolean = false) : Screen(activity) {
    override val view = FrameLayout(context)
    private val tiles = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
    }
    private val manage = PillButton(context, string(R.string.manage_profiles), Icon.PEN)
    private var managing = false
    private var dialog: PanelDialog? = null
    private var focusWait: ViewTreeObserver.OnWindowFocusChangeListener? = null
    private val clockView = clock(context).apply { applyClockSetting() }

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
        }
        column.addView(label(context, 36f, Tokens.textPrimary, Fonts.title(context)).apply { text = string(R.string.who_watching) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = context.dp(34) })
        column.addView(tiles)
        view.clipChildren = false
        view.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        view.addView(manage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = context.dp(30)
        })
        view.addView(clockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply {
            topMargin = context.dp(22)
            marginEnd = context.dp(32)
        })
        manage.setOnClickListener { setManaging(!managing) }
    }

    override fun onShown(first: Boolean) {
        clockView.applyClockSetting()
        rebuild()
        // Nobody signed in yet: straight to the sign-in, with this screen below for Back
        if (first && app.profiles.all().isEmpty()) {
            addProfile()
            return
        }
        // A plain launch with one profile without a PIN and the setting on: its home right away, this screen below for Back
        if (first && autoOpen) {
            profileToAutoOpen(app.profiles.all(), Prefs.skipProfilePicker(context))?.let {
                openOnceFocused(it)
                return
            }
        }
        super.onShown(first)
        refreshAvatars()
    }

    /**
     * Asks Jellyfin for each profile's picture: profiles imported from the first RawkoonTV came
     * without one, and a picture changed on the server shows here the next time.
     */
    private fun refreshAvatars() {
        for (profile in app.profiles.all()) {
            scope.launch {
                val tag = try {
                    JellyfinSdk.get(context).createApi(profile.jellyfinUrl, profile.jellyfinToken).userApi.getCurrentUser().content.primaryImageTag
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Offline or signed out: the tile keeps what it has
                    return@launch
                }
                val current = app.profiles.get(profile.id) ?: return@launch
                if (tag == current.avatarTag) return@launch
                app.profiles.save(current.copy(avatarTag = tag))
                refresh()
            }
        }
    }

    override fun focusDefault() {
        val last = app.profiles.lastUsed()?.id
        (tileFor(last) ?: tiles.getChildAt(0))?.requestFocus()
    }

    private fun tileFor(id: String?): View? =
        (0 until tiles.childCount).map { tiles.getChildAt(it) }.firstOrNull { (it as? ProfileTile)?.profile?.id == id }

    /** Rebuilds the tiles, keeping focus on the same profile when it is still there. */
    private fun refresh() {
        val focusedId = (view.findFocus() as? ProfileTile)?.profile?.id
        rebuild()
        if (focusedId != null) tileFor(focusedId)?.requestFocus()
    }

    private fun rebuild() {
        tiles.removeAllViews()
        val gap = context.dp(40)
        for (profile in app.profiles.all()) {
            val tile = ProfileTile(context, profile, app.images, managing)
            tile.setOnClickListener { pick(profile) }
            tiles.addView(tile, LinearLayout.LayoutParams(context.dp(ProfileTile.W), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        }
        val add = ProfileTile(context, null, app.images, managing)
        add.setOnClickListener { addProfile() }
        tiles.addView(add, LinearLayout.LayoutParams(context.dp(ProfileTile.W), ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun setManaging(value: Boolean) {
        managing = value
        manage.label.text = string(if (value) R.string.done else R.string.manage_profiles)
        val focusedId = (view.findFocus() as? ProfileTile)?.profile?.id
        rebuild()
        if (focusedId != null) {
            tileFor(focusedId)?.requestFocus()
        } else {
            manage.requestFocus()
        }
    }

    private fun pick(profile: Profile) {
        if (managing) {
            options(profile)
            return
        }
        if (profile.hasPin) {
            activity.push(PinScreen(activity, PinScreen.Mode.Verify(profile)) { open(profile) })
        } else {
            open(profile)
        }
    }

    /**
     * Opens [profile] once the window has focus. At launch it doesn't yet: a home shown then has
     * nothing focused when the window gains focus, so Android puts focus on the rail and the rows
     * never take it.
     */
    private fun openOnceFocused(profile: Profile) {
        if (view.hasWindowFocus()) return open(profile)
        val listener = object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (!hasFocus) return
                stopWaitingForFocus()
                // Not from inside the observer's dispatch, which the screen swap would change under it
                mainHandler.post { if (alive) open(profile) }
            }
        }
        focusWait = listener
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
    }

    /** The window observer outlives this screen: a wait still pending (a launcher card came first) must not keep it. */
    private fun stopWaitingForFocus() {
        focusWait?.let { view.viewTreeObserver.removeOnWindowFocusChangeListener(it) }
        focusWait = null
    }

    override fun destroy() {
        stopWaitingForFocus()
        super.destroy()
    }

    private fun open(profile: Profile) {
        // A profile whose saved Jellyfin id is damaged (an old import, a hand-edited file) must
        // offer to sign in again instead of taking the launch down with it
        try {
            JellyfinSession(context, profile)
        } catch (e: InvalidJellyfinIdException) {
            damagedSignIn(profile)
            return
        }
        app.profiles.markUsed(profile.id)
        activity.resetTo(ProfilesScreen(activity), HomeScreen(activity, app.profiles.get(profile.id) ?: profile))
    }

    /** The profile's stored account can't be used: the only fix is signing in again. */
    private fun damagedSignIn(profile: Profile) {
        dialog = ChoiceDialog(
            context,
            string(R.string.prof_damaged),
            listOf(
                string(R.string.prof_sign_in_again) to { changeServer(profile) },
                string(R.string.cancel) to {},
            ),
        ).also { it.open(view) }
    }

    private fun addProfile() {
        val url = Prefs.rawkoonUrl(context)
        activity.push(if (url == null) ServerScreen(activity) else SignInScreen(activity, url))
    }

    /** The profile's actions as a grid, its server under the title, and Sign out alone below the hairline. */
    private fun options(profile: Profile) {
        val all = app.profiles.all()
        val index = all.indexOfFirst { it.id == profile.id }
        val entries = mutableListOf<MenuDialog.Entry>()
        entries += MenuDialog.Entry(Icon.PEN, string(R.string.prof_rename)) {
            activity.push(RenameProfileScreen(activity, profile))
        }
        entries += MenuDialog.Entry(Icon.IMAGE, string(R.string.prof_avatar)) {
            activity.push(AvatarProfileScreen(activity, profile))
        }
        if (index > 0) entries += MenuDialog.Entry(Icon.BACK, string(R.string.prof_move_left)) { move(profile, -1) }
        if (index in 0 until all.lastIndex) entries += MenuDialog.Entry(Icon.ARROW_RIGHT, string(R.string.prof_move_right)) { move(profile, 1) }
        entries += if (profile.hasPin) {
            MenuDialog.Entry(Icon.LOCK, string(R.string.remove_pin)) {
                // keepPin false: the stored PIN would otherwise come back on this save
                app.profiles.save(profile.withPin(null), keepPin = false)
                clearPinThrottle(profile.id)
                refresh()
            }
        } else {
            MenuDialog.Entry(Icon.LOCK, string(R.string.set_pin)) {
                activity.push(PinScreen(activity, PinScreen.Mode.Create(profile)) { pin ->
                    // PBKDF2 blocking the main thread would freeze the tiles for a moment on a TV
                    scope.launch {
                        // The screen pops before this runs, so it has already rebuilt with the old tile
                        app.profiles.save(withContext(Dispatchers.Default) { profile.withPin(pin) })
                        clearPinThrottle(profile.id)
                        refresh()
                    }
                })
            }
        }
        entries += MenuDialog.Entry(Icon.SERVER, string(R.string.change_server)) { changeServer(profile) }
        dialog = MenuDialog(
            context,
            profile.name,
            entries,
            subtitle = serverName(profile),
            danger = MenuDialog.Entry(Icon.POWER, string(R.string.prof_sign_out)) { signOut(profile) },
        ).also { it.open(view) }
    }

    /** The profile's server, host only: that is what tells two of them apart at a glance. */
    private fun serverName(profile: Profile): String =
        Uri.parse(profile.jellyfinUrl.trimEnd('/')).host ?: profile.jellyfinUrl

    /** Moves the tile one place and keeps the focus on it. */
    private fun move(profile: Profile, delta: Int) {
        if (app.profiles.move(profile.id, delta)) refresh()
    }

    /**
     * Runs the sign-in again for a profile. Only a successful one replaces it (see
     * [FormScreen.finish]): backing out leaves the profile exactly as it was.
     */
    private fun changeServer(profile: Profile) {
        val url = profile.rawkoonUrl ?: Prefs.rawkoonUrl(context)
        activity.push(if (url == null) ServerScreen(activity, profile) else SignInScreen(activity, url, profile))
    }

    /** Forgets the profile here and on the launcher; the last one goes back to the onboarding. */
    private fun signOut(profile: Profile) {
        app.profiles.remove(profile.id)
        app.launcher.forget(profile.id)
        clearPinThrottle(profile.id)
        rebuild()
        if (app.profiles.all().isEmpty()) addProfile() else focusDefault()
    }

    /** A new or removed PIN starts clean: the wait left by the old one must not follow it. */
    private fun clearPinThrottle(profileId: String) {
        Prefs.of(context).edit()
            .remove(PinThrottle.failuresKey(profileId))
            .remove(PinThrottle.blockedKey(profileId))
            .apply()
    }

    override fun onBack(): Boolean {
        dialog?.takeIf { it.isAttachedToWindow }?.let {
            it.close()
            return true
        }
        if (managing) {
            setManaging(false)
            return true
        }
        return false
    }
}
