package cloud.rawkoon.tv.screens

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import cloud.rawkoon.tv.MainActivity
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.Screen
import cloud.rawkoon.tv.jellyfin.JellyfinSession
import cloud.rawkoon.tv.live.LiveKind
import cloud.rawkoon.tv.live.LivePage
import cloud.rawkoon.tv.ui.Fonts
import cloud.rawkoon.tv.ui.PillButton
import cloud.rawkoon.tv.ui.SettingRow
import cloud.rawkoon.tv.ui.Tokens
import cloud.rawkoon.tv.ui.applyClockSetting
import cloud.rawkoon.tv.ui.clock
import cloud.rawkoon.tv.ui.dp
import cloud.rawkoon.tv.ui.label
import cloud.rawkoon.tv.ui.noClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType

/**
 * SyncPlay groups for this profile's session: create a group, join an open one, leave it, and
 * see who is watching. The server owns membership; this page reads and joins through
 * [JellyfinSession] and keeps the shared controller ([cloud.rawkoon.tv.App.syncPlay]) in step,
 * so the player picks the group up wherever playback starts.
 *
 * Group updates reach the shared controller over the socket (through the player when one is
 * in the stack below this page, else through the base screen handler); this page reloads its
 * list from the [LiveKind.SYNCPLAY] page event alone, so each update loads exactly once.
 */
class SyncPlayScreen(activity: MainActivity, private val session: JellyfinSession) : Screen(activity) {
    override val view = FrameLayout(context)
    override val remoteSession: JellyfinSession get() = session
    override val livePage: LivePage get() = LivePage.SYNCPLAY

    private val controller get() = app.syncPlay
    private val clockView = clock(context).apply { applyClockSetting() }
    private val status = label(context, 15f, Tokens.textSoft, Fonts.medium(context), lines = 2)
    private val createButton = PillButton(context, string(R.string.syncplay_create), primary = true)
    private val leaveButton = PillButton(context, string(R.string.syncplay_leave))
    private val refreshButton = PillButton(context, string(R.string.syncplay_refresh))
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, context.dp(40))
    }.noClip()

    private var groups: List<GroupInfoDto> = emptyList()
    private var loading = true
    private var failed = false

    /** The list reload in flight, if any: a new load cancels it, so an older answer never overwrites a newer one. */
    private var loadJob: Job? = null

    init {
        controller.bind("${session.profile.id}:${session.userId}")
        val scroll = SettingsScroll(context).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            val room = context.dp(SCROLL_ROOM)
            setPadding(room, room, room, 0)
        }
        scroll.addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
        }.noClip()
        buttons.addView(createButton)
        buttons.addView(leaveButton)
        buttons.addView(refreshButton)
        createButton.setOnClickListener { createGroup() }
        leaveButton.setOnClickListener { leaveGroup() }
        refreshButton.setOnClickListener { load() }

        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(Tokens.CONTENT_START), context.dp(40), context.dp(Tokens.OVERSCAN_H), 0)
            // Focused pill buttons scale up and draw their focus ring past the buttons row's
            // bounds (which sit at this page's left padding): the page must not clip them
            clipChildren = false
            clipToPadding = false
        }
        page.addView(label(context, 34f, Tokens.textPrimary, Fonts.title(context)).apply { text = string(R.string.syncplay_title) })
        page.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
            bottomMargin = context.dp(12)
        })
        // Shifted left by the ring inset (RowsPage's queueBar pattern): the focused first button
        // scales up and its ring draws past the row's left edge, which sits at the page padding,
        // so the row starts one inset earlier — the pill itself still aligns at the content start
        page.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = -context.dp(Tokens.RING_INSET)
            bottomMargin = context.dp(16)
        })
        // The frame clips the list to its own bounds: the page around it doesn't clip (for the
        // pill rings above), so a scrolled list would otherwise draw up over the buttons and title
        val scrollFrame = FrameLayout(context)
        scrollFrame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(scrollFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { marginStart = -context.dp(SCROLL_ROOM) })
        view.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP))
        view.addView(clockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply {
            topMargin = context.dp(22)
            marginEnd = context.dp(32)
        })
        rebuild()
        load()
    }

    // No onRemoteCommand override: SyncPlay remote commands go to the player below (see
    // MainActivity) or to the base handler's controller update, and reloading the list from
    // both that and onLive loaded every update twice.

    override fun onLive(kinds: Set<LiveKind>) {
        if (LiveKind.SYNCPLAY in kinds) load()
    }

    override fun onShown(first: Boolean) {
        clockView.applyClockSetting()
        super.onShown(first)
        if (!first) load()
    }

    override fun focusDefault() {
        (firstGroupRow() ?: createButton).requestFocus()
    }

    private fun firstGroupRow(): View? {
        for (i in 0 until column.childCount) {
            val child = column.getChildAt(i)
            if (child is SettingRow) return child
        }
        return null
    }

    /** Reloads the open groups from the server; a failure shows the error line, never a crash. */
    private fun load() {
        loading = true
        failed = false
        rebuild()
        loadJob?.cancel()
        loadJob = launchLoading(onError = {
            loading = false
            failed = true
            rebuild()
        }) {
            groups = session.syncPlayGroups()
            loading = false
            rebuild()
        }
    }

    private fun createGroup() {
        launchLoading(onError = { showError() }) {
            val info = session.syncPlayCreateGroup(string(R.string.syncplay_group_name, session.profile.name))
            controller.onGroupJoined(info)
            Toast.makeText(context, string(R.string.syncplay_joined, info.groupName), Toast.LENGTH_LONG).show()
            load()
        }
    }

    private fun joinGroup(group: GroupInfoDto) {
        launchLoading(onError = { showError() }) {
            session.syncPlayJoinGroup(group.groupId)
            controller.onGroupJoined(runCatching { session.syncPlayGroup(group.groupId) }.getOrElse { group })
            Toast.makeText(context, string(R.string.syncplay_joined, group.groupName), Toast.LENGTH_LONG).show()
            load()
        }
    }

    private fun leaveGroup() {
        launchLoading(onError = { showError() }) {
            try {
                session.syncPlayLeaveGroup()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Leaving locally still holds: the server forgets a silent member on its own timeout
            }
            controller.leave()
            Toast.makeText(context, string(R.string.syncplay_left), Toast.LENGTH_LONG).show()
            load()
        }
    }

    private fun toggleIgnoreWait() {
        val next = !controller.ignoreWait
        launchLoading(onError = { showError() }) {
            session.syncPlaySetIgnoreWait(next)
            controller.setIgnoreWait(next)
            // A successful answer clears an earlier failure instead of leaving its error line up
            failed = false
            rebuild()
        }
    }

    private fun showError() {
        failed = true
        rebuild()
        Toast.makeText(context, string(R.string.syncplay_error), Toast.LENGTH_LONG).show()
    }

    /** Rebuilds the status line and the group list; focus returns to the row it was on, by tag. */
    private fun rebuild() {
        val focusedTag = view.findFocus()?.tag
        status.text = when {
            failed -> string(R.string.syncplay_error)
            controller.inGroup -> string(
                R.string.syncplay_in_group,
                controller.groupName.orEmpty(),
                controller.watchingCount,
            )
            else -> string(R.string.syncplay_hint)
        }
        leaveButton.visibility = if (controller.inGroup) View.VISIBLE else View.GONE
        createButton.visibility = if (controller.inGroup) View.GONE else View.VISIBLE

        column.removeAllViews()
        if (controller.inGroup) {
            header(string(R.string.syncplay_your_group))
            if (controller.participants.isNotEmpty()) {
                column.addView(
                    label(context, 14f, Tokens.textSoft, Fonts.medium(context), lines = 3).apply {
                        text = controller.participants.joinToString(", ")
                    },
                    LinearLayout.LayoutParams(context.dp(ROW_WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dp(Tokens.RING_INSET)
                        bottomMargin = context.dp(10)
                    },
                )
            }
            val ignoreWaitRow = SettingRow(context, string(R.string.syncplay_ignore_wait)).apply {
                tag = IGNORE_WAIT_TAG
                setValue(string(if (controller.ignoreWait) R.string.setting_on else R.string.setting_off))
                setOnClickListener { toggleIgnoreWait() }
            }
            column.addView(ignoreWaitRow, LinearLayout.LayoutParams(context.dp(ROW_WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        header(string(R.string.syncplay_open_groups))
        when {
            loading -> column.addView(
                label(context, 15f, Tokens.textMuted, Fonts.medium(context), lines = 2).apply { text = string(R.string.syncplay_loading) },
                LinearLayout.LayoutParams(context.dp(ROW_WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            groups.isEmpty() -> column.addView(
                label(context, 15f, Tokens.textMuted, Fonts.medium(context), lines = 3).apply { text = string(R.string.syncplay_no_groups) },
                LinearLayout.LayoutParams(context.dp(ROW_WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            else -> groups.forEach { group ->
                val current = group.groupId == controller.groupId
                val row = SettingRow(context, group.groupName).apply {
                    tag = group.groupId.toString()
                    setValue(
                        listOfNotNull(
                            if (current) string(R.string.syncplay_current) else null,
                            string(R.string.syncplay_watching_with, group.participants.size),
                            stateText(group.state),
                        ).joinToString(" · "),
                    )
                    setOnClickListener { if (!current) joinGroup(group) }
                }
                column.addView(row, LinearLayout.LayoutParams(context.dp(ROW_WIDTH), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        if (focusedTag != null) findByTag(column, focusedTag)?.requestFocus()
    }

    private fun findByTag(root: ViewGroup, tag: Any): View? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child.tag == tag) return child
            if (child is ViewGroup) findByTag(child, tag)?.let { return it }
        }
        return null
    }

    private fun header(title: String) {
        column.addView(
            label(context, 12f, Tokens.textMuted, Fonts.bold(context)).apply { text = title.uppercase() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(14)
                bottomMargin = context.dp(6)
                marginStart = context.dp(Tokens.RING_INSET)
            },
        )
    }

    private fun stateText(state: GroupStateType): String = string(
        when (state) {
            GroupStateType.PLAYING -> R.string.syncplay_state_playing
            GroupStateType.PAUSED -> R.string.syncplay_state_paused
            GroupStateType.WAITING -> R.string.syncplay_state_waiting
            GroupStateType.IDLE -> R.string.syncplay_state_idle
        },
    )

    private companion object {
        const val IGNORE_WAIT_TAG = "ignore-wait"
    }
}
