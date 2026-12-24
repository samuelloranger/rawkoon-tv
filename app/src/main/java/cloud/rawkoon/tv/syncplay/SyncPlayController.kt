package cloud.rawkoon.tv.syncplay

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs
import org.jellyfin.sdk.model.api.BufferRequestDto
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.GroupStateUpdate
import org.jellyfin.sdk.model.api.GroupUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdateReason
import org.jellyfin.sdk.model.api.ReadyRequestDto
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayGroupDoesNotExistUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupLeftUpdate
import org.jellyfin.sdk.model.api.SyncPlayLibraryAccessDeniedUpdate
import org.jellyfin.sdk.model.api.SyncPlayNotInGroupUpdate
import org.jellyfin.sdk.model.api.SyncPlayPlayQueueUpdate
import org.jellyfin.sdk.model.api.SyncPlayQueueItem
import org.jellyfin.sdk.model.api.SyncPlayStateUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserLeftUpdate

/**
 * What a SyncPlay message asks the player (or a page showing the group) to do. Pure values, so
 * the controller stays unit-testable without Android or a socket: [SyncPlayController] turns
 * Jellyfin's group updates and send-commands into these, and the player applies them.
 */
sealed interface SyncPlayAction {
    /**
     * Play at the group's position: seek to [positionMs] (the command-time position) and play
     * after [delayMs], or, when the moment has already passed ([delayMs] 0), seek to [expectedMs]
     * — the command position advanced to now — and play at once.
     */
    data class PlayAt(val positionMs: Long, val delayMs: Long, val expectedMs: Long) : SyncPlayAction

    data object Pause : SyncPlayAction
    data object Stop : SyncPlayAction
    data class SeekTo(val positionMs: Long) : SyncPlayAction

    /** Play a different group item than the one already on screen, paused unless [playing]. */
    data class PlayItem(
        val itemId: UUID,
        val playlistItemId: UUID?,
        val startMs: Long,
        val playing: Boolean,
    ) : SyncPlayAction

    /** Membership or the participant list changed; whoever shows it should redraw. */
    data object MembershipChanged : SyncPlayAction
}

/**
 * SyncPlay group state and decisions for one profile's session: who is in the group, what the
 * group is playing, and what an incoming command should do here given where this TV is.
 *
 * No Android and no clock of its own: callers pass the current time (epoch ms), so tests drive
 * drift, echo suppression and the ping cadence deterministically. Server times in SyncPlay
 * messages arrive as `LocalDateTime` already converted by the SDK into this device's zone
 * (its serializer encodes with the system offset and decodes instants to system wall-clock),
 * so they are read back at [ZoneId.systemDefault], never at UTC: reading them at UTC would
 * shift every timed command by the zone offset.
 *
 * The server broadcasts every member's commands to all members, this TV included, and a
 * [SendCommand] carries no sender: [recordSent] remembers what this TV last asked for, and
 * [isEcho] drops the broadcast of that same ask within a few seconds instead of applying it twice.
 */
class SyncPlayController {
    /** The session this state belongs to (profile + user); a change resets everything. */
    var sessionKey: String? = null
        private set

    var groupId: UUID? = null
        private set
    var groupName: String? = null
        private set
    var participants: List<String> = emptyList()
        private set
    var groupState: GroupStateType = GroupStateType.IDLE
        private set
    var ignoreWait: Boolean = false
        private set
    var playlist: List<SyncPlayQueueItem> = emptyList()
        private set
    var playingIndex: Int = -1
        private set

    /** The item this TV is playing and its server-side playlist id, when the group named one. */
    var currentItemId: UUID? = null
        private set
    var currentPlaylistItemId: UUID? = null
        private set

    val inGroup: Boolean get() = groupId != null

    /** How many are watching (this TV included), for the player's Watching-with-N line. */
    val watchingCount: Int get() = participants.size

    /** Whether the group's playlist holds an item after the playing one, for the server to advance everyone to. */
    val groupHasNext: Boolean get() = playingIndex >= 0 && playingIndex + 1 < playlist.size

    /** Whether the group's playlist holds an item before the playing one. */
    val groupHasPrevious: Boolean get() = playingIndex > 0 && playingIndex - 1 < playlist.size

    private var lastSentType: SendCommandType? = null
    private var lastSentPositionTicks: Long? = null
    private var lastSentAtMs: Long = Long.MIN_VALUE / 2
    private var lastPingAtMs: Long? = null

    /** Binds the controller to [key]'s session, resetting group state when the session changed. */
    fun bind(key: String): Boolean {
        if (sessionKey == key) return false
        sessionKey = key
        leave()
        return true
    }

    /** Clears membership and everything the group named. Used on leave and on a profile switch. */
    fun leave() {
        groupId = null
        groupName = null
        participants = emptyList()
        groupState = GroupStateType.IDLE
        playlist = emptyList()
        playingIndex = -1
        // The group item too: a PlayItem fetch still in flight must not pass its stale guard
        // (it compares against currentItemId) after leaving, or the hidden player would switch
        // to the ex-group's item solo
        currentItemId = null
        currentPlaylistItemId = null
        ignoreWait = false
        lastSentType = null
        lastSentPositionTicks = null
        lastPingAtMs = null
    }

    fun onGroupJoined(info: GroupInfoDto): SyncPlayAction {
        groupId = info.groupId
        groupName = info.groupName
        participants = info.participants
        groupState = info.state
        // The new group's playlist and preferences are its own: nothing from the last group carries over
        playlist = emptyList()
        playingIndex = -1
        // As in leave(): the last group's item must not let an in-flight PlayItem fetch through
        currentItemId = null
        currentPlaylistItemId = null
        ignoreWait = false
        return SyncPlayAction.MembershipChanged
    }

    fun onUserJoined(groupId: UUID, name: String): SyncPlayAction? {
        if (groupId != this.groupId) return null
        if (name.isNotBlank() && name !in participants) participants = participants + name
        return SyncPlayAction.MembershipChanged
    }

    fun onUserLeft(groupId: UUID, name: String): SyncPlayAction? {
        if (groupId != this.groupId) return null
        participants = participants - name
        return SyncPlayAction.MembershipChanged
    }

    fun setIgnoreWait(value: Boolean) {
        ignoreWait = value
    }

    /**
     * This TV started [itemId] locally (for example a manual play while already in a group).
     * A different item drops the playlist id the group named for the old one, so ready/buffering
     * reports cannot name it against this item's positions until the group names the new one.
     */
    fun onLocalItemStarted(itemId: UUID) {
        if (currentItemId != itemId) currentPlaylistItemId = null
        currentItemId = itemId
    }

    /**
     * A group update from the socket: updates membership/playlist state and returns what the
     * player should do about it, if anything. Updates for another group are ignored.
     */
    fun onGroupUpdate(update: GroupUpdate, nowMs: Long, currentPositionMs: Long? = null): SyncPlayAction? = when (update) {
        is SyncPlayGroupJoinedUpdate -> onGroupJoined(update.data)
        is SyncPlayGroupLeftUpdate -> if (update.groupId == groupId) {
            leave()
            SyncPlayAction.MembershipChanged
        } else null
        is SyncPlayUserJoinedUpdate -> onUserJoined(update.groupId, update.data)
        is SyncPlayUserLeftUpdate -> onUserLeft(update.groupId, update.data)
        is SyncPlayStateUpdate -> onStateUpdate(update.groupId, update.data)
        is SyncPlayPlayQueueUpdate -> onPlayQueueUpdate(update.groupId, update.data, currentPositionMs)
        // An error names the group it failed for: only that group's error ends this membership.
        // Tapping a stale or access-denied group B while in group A makes the server answer for B
        // before this TV leaves A, so clearing on B's error would strand a ghost member in A.
        // NotInGroup with the empty id is the exception: the session is in no group at all.
        is SyncPlayGroupDoesNotExistUpdate -> if (update.groupId == groupId) {
            leave()
            SyncPlayAction.MembershipChanged
        } else null
        is SyncPlayLibraryAccessDeniedUpdate -> if (update.groupId == groupId) {
            leave()
            SyncPlayAction.MembershipChanged
        } else null
        is SyncPlayNotInGroupUpdate -> if (update.groupId == groupId || update.groupId == EMPTY_UUID) {
            leave()
            SyncPlayAction.MembershipChanged
        } else null
    }

    /** Paused and Waiting both hold this TV still; Playing arrives with its position in a command. */
    fun onStateUpdate(groupId: UUID, update: GroupStateUpdate): SyncPlayAction? {
        if (groupId != this.groupId) return null
        groupState = update.state
        return when (update.state) {
            GroupStateType.PAUSED, GroupStateType.WAITING -> SyncPlayAction.Pause
            else -> null
        }
    }

    fun onPlayQueueUpdate(
        groupId: UUID,
        update: PlayQueueUpdate,
        currentPositionMs: Long? = null,
    ): SyncPlayAction? {
        if (groupId != this.groupId) return null
        // A queue update that changes the item while the group is not playing is the server's
        // "everyone buffer the new item" signal: play/next send only this, no StateUpdate, so
        // without deriving Waiting here nobody reports Ready and the group stalls to its timeout
        if (update.reason in ITEM_CHANGE_REASONS && !update.isPlaying) groupState = GroupStateType.WAITING
        playlist = update.playlist
        playingIndex = update.playingItemIndex
        val item = playlist.getOrNull(playingIndex) ?: return SyncPlayAction.MembershipChanged
        val startMs = ticksToMs(update.startPositionTicks)
        if (item.itemId != currentItemId) {
            currentItemId = item.itemId
            currentPlaylistItemId = item.playlistItemId
            return SyncPlayAction.PlayItem(item.itemId, item.playlistItemId, startMs, update.isPlaying)
        }
        currentPlaylistItemId = item.playlistItemId
        // The same item, said again with a new start (set current item, next/previous landing back): re-sync only past the tolerance
        if (currentPositionMs != null && needsCorrection(currentPositionMs, startMs)) {
            return SyncPlayAction.SeekTo(startMs)
        }
        return null
    }

    /**
     * A SyncPlay send-command: what this TV should do now, given where it is ([currentPositionMs],
     * null when no player is up). Echoes of this TV's own asks, commands for another group and
     * seeks already within tolerance all come back null.
     */
    fun onCommand(
        command: SendCommand,
        nowMs: Long,
        currentPositionMs: Long? = null,
        isPlaying: Boolean = false,
    ): SyncPlayAction? {
        if (groupId == null || command.groupId != groupId) return null
        if (isEcho(command, nowMs)) return null
        val whenMs = command.`when`.toEpochMs() ?: nowMs
        val positionMs = ticksToMs(command.positionTicks ?: 0L)
        return when (command.command) {
            SendCommandType.UNPAUSE -> SyncPlayAction.PlayAt(
                positionMs = positionMs,
                // A moment far in the future means this TV's clock and the server's disagree
                // (the server schedules a second or so ahead): play after the cap, not never
                delayMs = (whenMs - nowMs).coerceIn(0L, MAX_PLAY_DELAY_MS),
                expectedMs = expectedPositionMs(command, nowMs),
            )
            SendCommandType.PAUSE -> SyncPlayAction.Pause
            SendCommandType.STOP -> SyncPlayAction.Stop
            SendCommandType.SEEK -> {
                val expected = expectedPositionMs(command, nowMs)
                if (currentPositionMs != null && !needsCorrection(currentPositionMs, expected)) null
                else SyncPlayAction.SeekTo(expected)
            }
        }
    }

    /** Where a command puts playback at [nowMs]: its position, advanced by the time since its moment. */
    fun expectedPositionMs(command: SendCommand, nowMs: Long): Long {
        val positionMs = ticksToMs(command.positionTicks ?: 0L)
        val whenMs = command.`when`.toEpochMs() ?: return positionMs
        return (positionMs + (nowMs - whenMs).coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    /** True when [currentMs] is more than the drift tolerance from [expectedMs]. */
    fun needsCorrection(currentMs: Long, expectedMs: Long): Boolean =
        abs(currentMs - expectedMs) > DRIFT_TOLERANCE_MS

    /** Remembers a command this TV sent to the group, so its broadcast echo can be ignored. */
    fun recordSent(type: SendCommandType, positionTicks: Long?, nowMs: Long) {
        lastSentType = type
        lastSentPositionTicks = positionTicks
        lastSentAtMs = nowMs
    }

    /**
     * True when [command] is the server broadcasting back what this TV just sent: same type,
     * within [ECHO_WINDOW_MS]. Pause/unpause positions move with the clock, so only a seek's
     * position is compared (within a second).
     */
    fun isEcho(command: SendCommand, nowMs: Long): Boolean {
        if (lastSentType != command.command) return false
        if (nowMs - lastSentAtMs < 0 || nowMs - lastSentAtMs > ECHO_WINDOW_MS) return false
        if (command.command != SendCommandType.SEEK) return true
        val sent = lastSentPositionTicks ?: return true
        val received = command.positionTicks ?: return true
        return abs(sent - received) <= DRIFT_TOLERANCE_MS * TICKS_PER_MS
    }

    /** Whether a ping is due at [nowMs]; calling [notePing] after sending restarts the cadence. */
    fun pingDue(nowMs: Long, intervalMs: Long = PING_INTERVAL_MS): Boolean {
        val last = lastPingAtMs ?: return true
        return nowMs - last >= intervalMs
    }

    fun notePing(nowMs: Long) {
        lastPingAtMs = nowMs
    }

    /** The ready report for a buffered player: when (this device's zone, as the SDK encodes it), where it is, and whether it is playing. */
    fun readyRequest(at: LocalDateTime, positionMs: Long, isPlaying: Boolean): ReadyRequestDto? =
        ReadyRequestDto(at, msToTicks(positionMs), isPlaying, currentPlaylistItemId ?: return null)

    fun bufferingRequest(at: LocalDateTime, positionMs: Long, isPlaying: Boolean): BufferRequestDto? =
        BufferRequestDto(at, msToTicks(positionMs), isPlaying, currentPlaylistItemId ?: return null)

    companion object {
        /** How far apart two TVs may drift before a seek corrects it, in milliseconds. */
        const val DRIFT_TOLERANCE_MS = 1_000L

        /** How long a sent command is recognised as this TV's own echo, in milliseconds. */
        const val ECHO_WINDOW_MS = 5_000L

        /** How often a grouped player reports its ping, in milliseconds. */
        const val PING_INTERVAL_MS = 10_000L

        /** The longest a timed play may be scheduled ahead; beyond it the clocks disagree, so play sooner. */
        const val MAX_PLAY_DELAY_MS = 30_000L

        const val TICKS_PER_MS = 10_000L

        /** The id a "not in any group" update carries (all zeros); see [onGroupUpdate]. */
        val EMPTY_UUID: UUID = UUID(0L, 0L)

        /** Ticks (100 ns) to milliseconds, floored at 0. Kept local so this file stays Android-free. */
        fun ticksToMs(ticks: Long): Long = (ticks / TICKS_PER_MS).coerceAtLeast(0L)

        fun msToTicks(ms: Long): Long = ms.coerceAtLeast(0L) * TICKS_PER_MS

        /**
         * This server time as epoch ms, or null when it carries no usable instant. The SDK
         * delivers instants converted into the device zone, so the receiver is read at the
         * system zone. A timestamp the SDK could not parse comes back as [LocalDateTime.MIN]
         * (or MAX), whose epoch conversion overflows: null there, and callers fall back to
         * "now, at the command's position" instead of throwing inside command delivery.
         */
        fun LocalDateTime.toEpochMs(): Long? = try {
            atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (e: ArithmeticException) {
            null
        } catch (e: DateTimeException) {
            null
        }

        /** Reasons that move the group to a new item, as opposed to a restart of the same one. */
        val ITEM_CHANGE_REASONS = setOf(
            PlayQueueUpdateReason.NEW_PLAYLIST,
            PlayQueueUpdateReason.SET_CURRENT_ITEM,
            PlayQueueUpdateReason.NEXT_ITEM,
            PlayQueueUpdateReason.PREVIOUS_ITEM,
        )
    }
}
