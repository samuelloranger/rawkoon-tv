package cloud.rawkoon.tv.screens

import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.data.PinHash
import cloud.rawkoon.tv.data.PinThrottle
import cloud.rawkoon.tv.data.Prefs
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.Icon
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A profile's PIN: checking it before the profile opens, or choosing a new one (entered twice).
 * The remote's number keys work, and so does the on-screen keypad.
 */
class PinScreen(activity: MainActivity, private val mode: Mode, private val onDone: (String) -> Unit) : Screen(activity) {
    sealed interface Mode {
        val profile: Profile

        data class Verify(override val profile: Profile) : Mode
        data class Create(override val profile: Profile) : Mode
    }

    override val view = FrameLayout(context)
    private val title = label(context, 26f, Tokens.textPrimary, Fonts.title(context))
    private val message = label(context, 14f, Tokens.textMuted, Fonts.medium(context))
    private val dots = TextView(context).apply {
        textSize = 30f
        setTextColor(Tokens.textPrimary)
        letterSpacing = 0.4f
        gravity = Gravity.CENTER
    }
    private val keypad = GridLayout(context).apply { columnCount = 3 }.noClip()
    private var entered = ""
    private var first: String? = null

    private val profileId get() = mode.profile.id
    private val failuresKey get() = PinThrottle.failuresKey(profileId)
    private val blockedKey get() = PinThrottle.blockedKey(profileId)

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }.noClip()
        column.addView(title)
        column.addView(message, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) })
        column.addView(dots, LinearLayout.LayoutParams(context.dp(260), context.dp(48)).apply { topMargin = context.dp(14) })
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", Icon.BACK, "0", Icon.CHECK)
        for (key in keys) {
            val glyph = key == Icon.BACK || key == Icon.CHECK
            val button = PillButton(context, if (glyph) "" else key, if (glyph) key else null, primary = key == Icon.CHECK, height = 44)
            button.setOnClickListener {
                when (key) {
                    Icon.BACK -> erase()
                    Icon.CHECK -> submit()
                    else -> type(key)
                }
            }
            keypad.addView(button, GridLayout.LayoutParams().apply { width = context.dp(78); setMargins(context.dp(4), context.dp(2), context.dp(4), context.dp(2)) })
        }
        column.addView(keypad, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(12) })
        view.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        reset()
    }

    private fun reset() {
        entered = ""
        title.text = when (mode) {
            is Mode.Verify -> string(R.string.pin_title, mode.profile.name)
            is Mode.Create -> string(if (first == null) R.string.pin_new else R.string.pin_confirm)
        }
        render()
    }

    private fun render() {
        dots.text = if (entered.isEmpty()) "" else "●".repeat(entered.length)
    }

    private fun type(digit: String) {
        // A wrong PIN is refused on the remote's number keys too, or the wait counts for nothing
        if (mode is Mode.Verify && blockedSeconds() > 0) {
            showWait()
            return
        }
        if (entered.length >= LENGTH) return
        entered += digit
        message.text = ""
        render()
        // A right PIN opens at once; a wrong one waits for the check key
        if (mode is Mode.Verify && entered.length >= LENGTH) tryVerify()
    }

    private fun erase() {
        entered = entered.dropLast(1)
        render()
    }

    private fun submit() {
        if (entered.length < LENGTH) {
            message.text = string(R.string.pin_too_short)
            return
        }
        when (mode) {
            is Mode.Verify -> when {
                blockedSeconds() > 0 -> showWait()
                else -> tryVerify()
            }
            is Mode.Create -> when (val previous = first) {
                null -> {
                    first = entered
                    reset()
                }
                entered -> finish(entered)
                else -> {
                    first = null
                    message.text = string(R.string.pin_mismatch)
                    reset()
                }
            }
        }
    }

    /** The candidate under check; PBKDF2 is slow enough on TV hardware to freeze the keys if run here. */
    private var checking: String? = null

    /**
     * Checks [entered] off the main thread: PBKDF2 takes long enough on TV hardware to freeze the
     * keys if run here. The digits cannot change before the answer lands — they are already at
     * [LENGTH] and only erase can go back — so a mismatch is the one just typed.
     */
    private fun tryVerify() {
        val candidate = entered
        if (candidate.length < LENGTH || checking == candidate) return
        checking = candidate
        val profile = mode.profile
        scope.launch {
            val matches = withContext(Dispatchers.Default) { profile.checkPin(candidate) }
            if (checking == candidate) checking = null
            if (!alive || entered != candidate) return@launch
            if (matches) verified(candidate) else wrong()
        }
    }

    /** The PIN matched: forget the failed tries and upgrade a legacy hash now that the PIN is known. */
    private suspend fun verified(pin: String) {
        Prefs.of(context).edit().remove(failuresKey).remove(blockedKey).apply()
        val current = app.profiles.get(profileId) ?: mode.profile
        if (PinHash.needsUpgrade(current.pinHash)) {
            // Hashing blocks: the upgrade is worth the off-thread hop even once
            val upgraded = withContext(Dispatchers.Default) { current.withPin(pin) }
            app.profiles.save(upgraded)
        }
        finish(pin)
    }

    /** A wrong PIN: after three, the next tries wait longer and longer, kept across a screen recreate. */
    private fun wrong() {
        val prefs = Prefs.of(context)
        val failures = prefs.getInt(failuresKey, 0) + 1
        prefs.edit().putInt(failuresKey, failures).apply()
        val cooldown = PinThrottle.cooldownMs(failures)
        if (cooldown > 0) prefs.edit().putLong(blockedKey, System.currentTimeMillis() + cooldown).apply()
        message.text = string(R.string.pin_wrong)
        reset()
        if (cooldown > 0) showWait()
    }

    /** Seconds left before the next try, rounded up; 0 when there is no wait. */
    private fun blockedSeconds(): Long {
        val left = Prefs.of(context).getLong(blockedKey, 0L) - System.currentTimeMillis()
        return if (left > 0) (left + 999) / 1_000 else 0
    }

    private fun showWait() {
        mainHandler.removeCallbacks(countdown)
        countdown.run()
    }

    /** Keeps the remaining seconds on screen while the wait runs, then clears the message. */
    private val countdown = object : Runnable {
        override fun run() {
            val left = blockedSeconds()
            if (left <= 0) {
                message.text = ""
                return
            }
            message.text = string(R.string.prof_pin_wait, left)
            mainHandler.postDelayed(this, 1_000)
        }
    }

    override fun onShown(first: Boolean) {
        super.onShown(first)
        if (mode is Mode.Verify && blockedSeconds() > 0) showWait()
    }

    private fun finish(pin: String) {
        activity.pop()
        onDone(pin)
    }

    override fun focusDefault() {
        keypad.getChildAt(0)?.requestFocus()
    }

    override fun onKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val code = event.keyCode
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            type((code - KeyEvent.KEYCODE_0).toString())
            return true
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            erase()
            return true
        }
        return false
    }

    private companion object {
        /** Four digits, no more and no fewer: the dots and the auto-check assume it. */
        const val LENGTH = 4
    }
}

