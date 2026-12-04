package cloud.rawkoon.tv.screens

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.data.Images
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.jellyfin.MediaItem
import cloud.rawkoon.tv.jellyfin.RemoteArt
import cloud.rawkoon.tv.rawkoon.RawkoonDiscover
import cloud.rawkoon.tv.rawkoon.rawkoonDiscover
import cloud.rawkoon.tv.ui.CaptionColumn
import cloud.rawkoon.tv.ui.FocusMotion
import cloud.rawkoon.tv.ui.Focusable
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.PosterFrame
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.dpf
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.ImageType

/**
 * Picks [item]'s poster, background or logo. A movie or show in Rawkoon's library gets Rawkoon's
 * choices and is saved through Rawkoon, which sets it in Jellyfin too, so Rawkoon's apps show it as
 * well; anything else, and every logo (Rawkoon has none), gets what Jellyfin's image providers
 * offer. The current image comes first; choosing another has the server download it and keep it,
 * then [onPicked] gets the item with its new image URLs and the page goes back. Back waits while it
 * saves, for [SAVE_TIMEOUT_MS] at most.
 */
class ArtworkScreen(
    activity: MainActivity,
    private val session: JellyfinSession,
    private val item: MediaItem,
    private val type: ImageType,
    private val onPicked: (MediaItem) -> Unit,
) : Screen(activity) {
    override val view = FrameLayout(context)
    private val poster = type == ImageType.PRIMARY
    private val logo = type == ImageType.LOGO
    private val status = label(context, 15f, Tokens.textMuted, Fonts.medium(context))
    private val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }.noClip()
    private val tiles = mutableListOf<ArtTile>()
    private var saving = false
    private val kind = when {
        poster -> "poster"
        logo -> "logo"
        else -> "backdrop"
    }

    /** Rawkoon and the title's id there, when the choices came from Rawkoon: a pick is then saved through it. */
    private var rawkoon: Pair<RawkoonDiscover, Int>? = null

    init {
        view.setBackgroundColor(Tokens.background)
        val header = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        header.addView(label(context, 28f, Tokens.textPrimary, Fonts.title(context)).apply {
            text = string(
                when {
                    poster -> R.string.art_title_poster
                    logo -> R.string.title_art_title_logo
                    else -> R.string.art_title_background
                },
            )
        })
        header.addView(label(context, 15f, Tokens.textSoft, Fonts.medium(context)).apply {
            text = listOfNotNull(item.seriesName, item.title).distinct().joinToString(" · ")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(6) })
        header.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(14) })
        view.addView(header, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = context.dp(SIDE)
            topMargin = context.dp(36)
        })
        val room = context.dp(Tokens.RING_INSET * 3)
        val scroll = ScrollView(context).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(context.dp(SIDE) - room, room, 0, context.dp(40))
        }
        scroll.addView(grid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = context.dp(GRID_TOP) })
        load()
    }

    private fun load() {
        status.text = string(R.string.art_loading)
        val current = when {
            poster -> item.posterUrl
            logo -> item.logoUrl
            else -> item.backdropUrl
        }
        // A logo is drawn whole in a wide frame: cropping it would cut the wordmark
        val artW = when {
            poster -> Tokens.POSTER_W
            logo -> LOGO_W
            else -> Tokens.LAND_W
        }
        val artH = when {
            poster -> Tokens.POSTER_H
            logo -> LOGO_H
            else -> Tokens.LAND_H
        }
        val perRow = when {
            poster -> POSTERS_PER_ROW
            logo -> LOGOS_PER_ROW
            else -> BACKDROPS_PER_ROW
        }
        val radius = context.dpf(if (logo) 0f else Tokens.CARD_RADIUS)
        launchLoading(onError = { status.text = string(R.string.art_error) }) {
            // Rawkoon's choices when it has the title; Jellyfin's when it doesn't, offers none, or is slow.
            // It has no logos, so a logo always comes from Jellyfin's providers.
            val fromRawkoon = if (logo) null else withTimeoutOrNull(RAWKOON_TIMEOUT_MS) {
                findInRawkoon()?.let { found -> rawkoonArt(found)?.let { found to it } }
            }
            rawkoon = fromRawkoon?.first
            val offered = fromRawkoon?.second ?: session.remoteArt(item.id, type)
            status.text = when {
                offered.isNotEmpty() -> string(if (logo) R.string.title_art_hint_logo else R.string.art_hint)
                else -> string(R.string.art_none)
            }
            val all = listOfNotNull(current?.let { null to it }) + offered.map { it to it.previewUrl(if (poster) "w342" else if (logo) "w500" else "w780") }
            all.chunked(perRow).forEach { chunk ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }.noClip()
                chunk.forEach { (art, preview) ->
                    // The current image has no RemoteArt: it is what the server shows now, sized like a card
                    val src = if (art != null) preview else when {
                        poster -> "$preview&fillWidth=${context.dp(Tokens.POSTER_W)}"
                        logo -> "$preview&maxWidth=${context.dp(LOGO_W)}"
                        else -> "$preview&fillWidth=${context.dp(Tokens.LAND_W)}"
                    }
                    val caption = if (art == null) string(R.string.art_current) to null else (art.provider ?: "") to art.details()
                    val tile = ArtTile(context, app.images, src, context.dp(artW), context.dp(artH), radius, contain = logo, caption) { alive }
                    tile.setOnClickListener { if (art == null) activity.pop() else pick(art) }
                    tiles += tile
                    // The tile's own size, which leaves room for its caption under the art
                    row.addView(tile, (tile.layoutParams as LinearLayout.LayoutParams).apply { marginEnd = context.dp(GAP) })
                }
                grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(GAP) })
            }
            // The first offer, not the current image: it is what someone opening this page came to change
            (tiles.getOrNull(if (current != null) 1 else 0) ?: tiles.firstOrNull())?.requestFocus()
        }
    }

    private fun pick(art: RemoteArt) {
        if (saving) return
        saving = true
        status.text = string(R.string.art_saving)
        scope.launch {
            val updated = try {
                // The server fetches the image from the provider: a stalled provider must not hold the page
                withTimeoutOrNull(SAVE_TIMEOUT_MS) {
                    save(art)
                    session.item(item.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (updated == null) {
                saving = false
                status.text = string(R.string.art_hint)
                Toast.makeText(context, R.string.action_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            onPicked(updated)
            activity.pop()
        }
    }

    /** The title in Rawkoon's library, when the profile is linked and Rawkoon has it; null otherwise. */
    private suspend fun findInRawkoon(): Pair<RawkoonDiscover, Int>? {
        if (item.kind != MediaItem.Kind.MOVIE && item.kind != MediaItem.Kind.SERIES) return null
        val tmdbId = item.libraryTmdbId ?: return null
        val api = (app.profiles.get(session.profile.id) ?: session.profile).rawkoonDiscover(context) ?: return null
        val id = try {
            api.status(item.kind == MediaItem.Kind.MOVIE, tmdbId).library?.id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return id?.let { api to it }
    }

    private suspend fun rawkoonArt(found: Pair<RawkoonDiscover, Int>): List<RemoteArt>? = try {
        found.first.artwork(found.second, kind).takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Through Rawkoon, which sets Jellyfin too, when the choices came from it; Jellyfin directly otherwise, or when Rawkoon couldn't. */
    private suspend fun save(art: RemoteArt) {
        val (api, id) = rawkoon ?: return session.setArt(item.id, type, art.url)
        val synced = try {
            api.setArtwork(id, kind, art.url) == "synced"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!synced) session.setArt(item.id, type, art.url)
    }

    override fun focusDefault() {
        tiles.firstOrNull()?.requestFocus()
    }

    /** Leaving while the server saves would drop the card's update: Back waits for it. */
    override fun onBack(): Boolean = saving

    /** One image to choose: the art in a card's frame, its provider and size under it. [contain] draws a logo whole in its frame. */
    @SuppressLint("ViewConstructor")
    private class ArtTile(
        context: Context,
        images: Images,
        url: String,
        artW: Int,
        artH: Int,
        radius: Float,
        contain: Boolean,
        caption: Pair<String, String?>,
        isCurrent: () -> Boolean,
    ) : Focusable(context) {
        private val frame = PosterFrame(context, artW, artH, radius)
        override val motion = FocusMotion(frame, frame.ring, raise = false)

        init {
            contentDescription = listOfNotNull(caption.first, caption.second).joinToString(", ")
            val captionH = context.dp(Tokens.CAPTION_H)
            layoutParams = LinearLayout.LayoutParams(frame.outerW, frame.outerH + context.dp(Tokens.CAPTION_GAP) + captionH)
            addView(frame, frame.frameParams())
            addView(CaptionColumn(context, caption.first, caption.second), LayoutParams(artW, captionH, Gravity.BOTTOM).apply { leftMargin = context.dp(Tokens.RING_INSET) })
            listenForFocus()
            var waited = false
            images.load(url, artW, artH, radius, contain = contain, isCurrent = isCurrent) { frame.art.show(it, fading = waited) }
            waited = true
        }
    }

    private companion object {
        const val SIDE = 64
        const val GRID_TOP = 150
        const val GAP = 10
        const val POSTERS_PER_ROW = 7
        const val BACKDROPS_PER_ROW = 4
        const val LOGOS_PER_ROW = 4

        /** A logo's box: wide and short, as wordmarks are. */
        const val LOGO_W = 210
        const val LOGO_H = 80
        const val SAVE_TIMEOUT_MS = 30_000L

        /** How long the Rawkoon lookup may hold the page before Jellyfin's choices are shown instead. */
        const val RAWKOON_TIMEOUT_MS = 4_000L
    }
}
