package cloud.rawkoon.tv.screens

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.data.Images
import cloud.rawkoon.tv.data.Profile
import cloud.rawkoon.tv.jellyfin.ImageUrls
import cloud.rawkoon.tv.ui.AvatarPresets
import cloud.rawkoon.tv.ui.FlatView
import cloud.rawkoon.tv.ui.FocusMotion
import cloud.rawkoon.tv.ui.Focusable
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.SearchField
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.fill
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip

/**
 * Renaming a profile. It is local on purpose: the Jellyfin user keeps its own name, and only the
 * name on this TV changes. A blank name is refused rather than saved.
 */
class RenameProfileScreen(activity: MainActivity, private val profile: Profile) :
    FormScreen(activity, activity.getString(R.string.prof_rename_title), activity.getString(R.string.prof_rename_hint)) {
    private val field = SearchField(context, hint = string(R.string.prof_name_label), onChanged = {}, onSearch = ::save)
    private val saveButton = PillButton(context, string(R.string.prof_save), primary = true)

    init {
        field.setText(profile.name)
        column.addView(field, LinearLayout.LayoutParams(context.dp(FIELD_W), context.dp(44)))
        column.addView(saveButton, wrap().apply { topMargin = context.dp(14) })
        column.addView(status, LinearLayout.LayoutParams(context.dp(FIELD_W), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(10) })
        saveButton.setOnClickListener { save() }
    }

    override fun focusDefault() {
        field.requestFocus()
        field.setSelection(field.text.length)
    }

    private fun save() {
        val name = field.text.toString().trim()
        if (name.isEmpty()) {
            status.text = string(R.string.prof_name_blank)
            return
        }
        // Local rename only: the Jellyfin user is not renamed
        app.profiles.save(profile.copy(name = name))
        activity.pop()
    }

    private companion object {
        const val FIELD_W = 380
    }
}

/**
 * Choosing a profile's avatar: the server's picture, or one of the local coloured discs. Picking
 * saves at once and goes back; nothing is uploaded to Jellyfin.
 */
class AvatarProfileScreen(activity: MainActivity, private val profile: Profile) :
    FormScreen(activity, activity.getString(R.string.prof_avatar_title), activity.getString(R.string.prof_avatar_hint)) {
    private val choices = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
    }.noClip()

    private val presets: List<Int?> = listOf(null) + (0 until AvatarPresets.count).toList()

    init {
        column.addView(choices, wrap().apply { topMargin = context.dp(8) })
        val gap = context.dp(10)
        for (preset in presets) {
            val choice = AvatarChoice(context, profile, preset, app.images, ::pick)
            choices.addView(choice, LinearLayout.LayoutParams(context.dp(SIZE), context.dp(SIZE)).apply {
                marginStart = gap
                marginEnd = gap
            })
        }
    }

    override fun focusDefault() {
        val index = presets.indexOf(profile.avatarPreset).takeIf { it >= 0 } ?: 0
        choices.getChildAt(index)?.requestFocus()
    }

    private fun pick(preset: Int?) {
        app.profiles.save(profile.copy(avatarPreset = preset))
        activity.pop()
    }

    private companion object {
        const val SIZE = 84
    }
}

/**
 * One avatar to pick: a coloured disc with the name's initial, or the server's picture drawn over
 * it for the null preset. [motion] gives it the shared ring and lift.
 */
@SuppressLint("ViewConstructor")
private class AvatarChoice(
    context: Context,
    profile: Profile,
    private val preset: Int?,
    images: Images,
    onPicked: (Int?) -> Unit,
) : Focusable(context) {
    private val ring = FlatView(context)
    override val motion = FocusMotion(this, ring)

    @Volatile
    private var alive = true

    init {
        contentDescription = if (preset == null) {
            context.getString(R.string.prof_avatar_server)
        } else {
            context.getString(R.string.prof_avatar_preset, preset + 1)
        }
        val size = context.dp(SIZE)
        val gap = context.dp(6)
        clipChildren = false
        val disc = FrameLayout(context).apply { clipChildren = false }
        disc.addView(label(context, 30f, Tokens.textSoft, Fonts.title(context)).apply {
            text = profile.name.take(1).uppercase()
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(preset?.let(AvatarPresets::color) ?: Tokens.surfaceHigh)
            }
        }, fill())
        if (preset == null) {
            val image = ImageView(context)
            disc.addView(image, fill())
            profile.avatarTag?.let { tag ->
                val url = ImageUrls(profile.jellyfinUrl).user(profile.jellyfinUserId, tag)
                images.load(url, size, size, size / 2f, isCurrent = { alive }) { image.setImageBitmap(it) }
            } ?: run { image.visibility = View.GONE }
        }
        addView(disc, LayoutParams(size, size))
        ring.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(context.dp(3), Tokens.ring)
        }
        ring.alpha = 0f
        addView(ring, LayoutParams(size + gap * 2, size + gap * 2, Gravity.CENTER).apply { setMargins(-gap, -gap, -gap, -gap) })
        setOnClickListener { onPicked(preset) }
        setOnFocusChangeListener { _, focused -> motion.focus(focused) }
    }

    override fun onDetachedFromWindow() {
        alive = false
        super.onDetachedFromWindow()
    }

    private companion object {
        const val SIZE = 84
    }
}
