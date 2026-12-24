package cloud.rawkoon.tv.syncplay

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupRepeatMode
import org.jellyfin.sdk.model.api.GroupShuffleMode
import org.jellyfin.sdk.model.api.GroupStateType
import org.jellyfin.sdk.model.api.GroupStateUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdate
import org.jellyfin.sdk.model.api.PlayQueueUpdateReason
import org.jellyfin.sdk.model.api.PlaybackRequestType
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayGroupDoesNotExistUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupLeftUpdate
import org.jellyfin.sdk.model.api.SyncPlayLibraryAccessDeniedUpdate
import org.jellyfin.sdk.model.api.SyncPlayNotInGroupUpdate
import org.jellyfin.sdk.model.api.SyncPlayPlayQueueUpdate
import org.jellyfin.sdk.model.api.SyncPlayQueueItem
import org.jellyfin.sdk.model.api.SyncPlayStateUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayUserLeftUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlayControllerTest {
    private val groupId = UUID.randomUUID()
    private val itemA = UUID.randomUUID()
    private val itemB = UUID.randomUUID()
    private val playlistA = UUID.randomUUID()
    private val playlistB = UUID.randomUUID()

    /** An arbitrary fixed instant (epoch ms) all scenarios run from. */
    private val t0 = 1_700_000_000_000L

    /** The server time for [epochMs] as the SDK delivers it: the instant in this device's zone. */
    private fun at(epochMs: Long): LocalDateTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())

    private fun info(
        participants: List<String> = listOf("Alex", "Sam"),
        state: GroupStateType = GroupStateType.IDLE,
    ) = GroupInfoDto(groupId, "Movie night", state, participants, at(t0))

    private fun joined(): SyncPlayController = SyncPlayController().also {
        it.bind("profile:user")
        it.onGroupJoined(info())
    }

    private fun command(
        type: SendCommandType,
        positionMs: Long? = null,
        whenMs: Long = t0,
        group: UUID = groupId,
    ) = SendCommand(
        groupId = group,
        playlistItemId = playlistA,
        `when` = at(whenMs),
        positionTicks = positionMs?.let(SyncPlayController::msToTicks),
        command = type,
        emittedAt = at(whenMs),
    )

    private fun queueUpdate(
        item: UUID = itemB,
        playlistItem: UUID = playlistB,
        index: Int = 0,
        startMs: Long = 0,
        playing: Boolean = false,
        reason: PlayQueueUpdateReason = PlayQueueUpdateReason.NEW_PLAYLIST,
    ) = PlayQueueUpdate(
        reason = reason,
        lastUpdate = at(t0),
        playlist = listOf(SyncPlayQueueItem(item, playlistItem)),
        playingItemIndex = index,
        startPositionTicks = SyncPlayController.msToTicks(startMs),
        isPlaying = playing,
        shuffleMode = GroupShuffleMode.SORTED,
        repeatMode = GroupRepeatMode.REPEAT_NONE,
    )

    @Test
    fun `joining a group records who is watching`() {
        val controller = joined()
        assertTrue(controller.inGroup)
        assertEquals(groupId, controller.groupId)
        assertEquals(listOf("Alex", "Sam"), controller.participants)
        assertEquals(2, controller.watchingCount)
    }

    @Test
    fun `a member joining or leaving updates the watching list, another group does not`() {
        val controller = joined()
        controller.onGroupUpdate(SyncPlayUserJoinedUpdate(groupId, "Jo"), t0)
        assertEquals(listOf("Alex", "Sam", "Jo"), controller.participants)
        controller.onGroupUpdate(SyncPlayUserLeftUpdate(groupId, "Alex"), t0)
        assertEquals(listOf("Sam", "Jo"), controller.participants)
        assertNull(controller.onGroupUpdate(SyncPlayUserJoinedUpdate(UUID.randomUUID(), "Nope"), t0))
        assertFalse("Nope" in controller.participants)
    }

    @Test
    fun `pause from the group pauses here, and a paused group state does too`() {
        val controller = joined()
        assertEquals(SyncPlayAction.Pause, controller.onCommand(command(SendCommandType.PAUSE), t0))
        val state = SyncPlayStateUpdate(groupId, GroupStateUpdate(GroupStateType.PAUSED, PlaybackRequestType.PAUSE))
        assertEquals(SyncPlayAction.Pause, controller.onGroupUpdate(state, t0))
        assertEquals(GroupStateType.PAUSED, controller.groupState)
    }

    @Test
    fun `an unpause timed for the future plays at its position when its moment comes`() {
        val controller = joined()
        val action = controller.onCommand(
            command(SendCommandType.UNPAUSE, positionMs = 10_000, whenMs = t0 + 1_500),
            nowMs = t0,
        ) as SyncPlayAction.PlayAt
        assertEquals(10_000L, action.positionMs)
        assertEquals(1_500L, action.delayMs)
        assertEquals(10_000L, action.expectedMs)
    }

    @Test
    fun `an unpause timed far beyond a sane schedule plays after the cap, not never`() {
        val controller = joined()
        val action = controller.onCommand(
            command(SendCommandType.UNPAUSE, positionMs = 10_000, whenMs = t0 + 600_000),
            nowMs = t0,
        ) as SyncPlayAction.PlayAt
        assertEquals(SyncPlayController.MAX_PLAY_DELAY_MS, action.delayMs)
        assertEquals(10_000L, action.expectedMs)
    }

    @Test
    fun `an unpause already due expects the position advanced by the time since`() {
        val controller = joined()
        val action = controller.onCommand(
            command(SendCommandType.UNPAUSE, positionMs = 10_000, whenMs = t0 - 2_000),
            nowMs = t0,
        ) as SyncPlayAction.PlayAt
        assertEquals(0L, action.delayMs)
        assertEquals(12_000L, action.expectedMs)
    }

    @Test
    fun `a seek within a second of here is left alone, a bigger drift is corrected`() {
        val controller = joined()
        val seek = command(SendCommandType.SEEK, positionMs = 60_000, whenMs = t0)
        assertNull("600ms drift", controller.onCommand(seek, t0, currentPositionMs = 60_600))
        assertNull("exactly at tolerance", controller.onCommand(seek, t0, currentPositionMs = 61_000))
        assertEquals(
            SyncPlayAction.SeekTo(60_000),
            controller.onCommand(seek, t0, currentPositionMs = 61_001),
        )
    }

    @Test
    fun `the echo of this TV's own pause is ignored, a later pause from elsewhere is not`() {
        val controller = joined()
        controller.recordSent(SendCommandType.PAUSE, SyncPlayController.msToTicks(5_000), t0)
        assertNull(controller.onCommand(command(SendCommandType.PAUSE, positionMs = 5_000), t0 + 1_000))
        assertEquals(
            SyncPlayAction.Pause,
            controller.onCommand(command(SendCommandType.PAUSE, positionMs = 5_000), t0 + 6_000),
        )
    }

    @Test
    fun `a seek echo at the same position is ignored, a seek elsewhere is applied`() {
        val controller = joined()
        controller.recordSent(SendCommandType.SEEK, SyncPlayController.msToTicks(30_000), t0)
        assertNull(controller.onCommand(command(SendCommandType.SEEK, positionMs = 30_500), t0 + 500))
        // Half a second has passed since the seek's moment, so the expected position has advanced with it
        assertEquals(
            SyncPlayAction.SeekTo(90_500),
            controller.onCommand(command(SendCommandType.SEEK, positionMs = 90_000), t0 + 500, currentPositionMs = 31_000),
        )
    }

    @Test
    fun `leaving the group clears membership and stops sync commands`() {
        val controller = joined()
        controller.onLocalItemStarted(itemA)
        controller.leave()
        assertFalse(controller.inGroup)
        assertEquals(emptyList<String>(), controller.participants)
        assertNull(controller.onCommand(command(SendCommandType.PAUSE), t0))
    }

    @Test
    fun `a group-left update clears membership`() {
        val controller = joined()
        assertEquals(
            SyncPlayAction.MembershipChanged,
            controller.onGroupUpdate(SyncPlayGroupLeftUpdate(groupId, "Sam"), t0),
        )
        assertFalse(controller.inGroup)
    }

    @Test
    fun `binding to another session resets the group`() {
        val controller = joined()
        assertTrue(controller.bind("other-profile:other-user"))
        assertFalse(controller.inGroup)
        assertEquals("other-profile:other-user", controller.sessionKey)
    }

    @Test
    fun `an error update for another group keeps this membership`() {
        val controller = joined()
        val other = UUID.randomUUID()
        // Answering for group B (stale row tapped, access denied) must not end group A here:
        // the server still counts this TV in A, so clearing A locally would strand a ghost member
        assertNull(controller.onGroupUpdate(SyncPlayGroupDoesNotExistUpdate(other, "nope"), t0))
        assertNull(controller.onGroupUpdate(SyncPlayLibraryAccessDeniedUpdate(other, "nope"), t0))
        assertNull(controller.onGroupUpdate(SyncPlayNotInGroupUpdate(other, "nope"), t0))
        assertTrue(controller.inGroup)
        assertEquals(groupId, controller.groupId)
        assertEquals(listOf("Alex", "Sam"), controller.participants)
    }

    @Test
    fun `an error update for this group ends the membership, as does not-in-any-group`() {
        val doesNotExist = joined()
        doesNotExist.onGroupUpdate(SyncPlayGroupDoesNotExistUpdate(groupId, "gone"), t0)
        assertFalse(doesNotExist.inGroup)

        val denied = joined()
        denied.onGroupUpdate(SyncPlayLibraryAccessDeniedUpdate(groupId, "denied"), t0)
        assertFalse(denied.inGroup)

        val noGroup = joined()
        noGroup.onGroupUpdate(SyncPlayNotInGroupUpdate(SyncPlayController.EMPTY_UUID, "none"), t0)
        assertFalse(noGroup.inGroup)
    }

    @Test
    fun `joining another group resets the last group's playlist and preferences`() {
        val controller = joined()
        controller.onLocalItemStarted(itemA)
        controller.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(item = itemA, playlistItem = playlistA)),
            t0,
        )
        controller.setIgnoreWait(true)
        val other = UUID.randomUUID()
        controller.onGroupJoined(GroupInfoDto(other, "Other night", GroupStateType.IDLE, listOf("Jo"), at(t0)))
        assertEquals(other, controller.groupId)
        assertEquals(emptyList<SyncPlayQueueItem>(), controller.playlist)
        assertEquals(-1, controller.playingIndex)
        assertNull(controller.currentPlaylistItemId)
        assertFalse(controller.ignoreWait)
        // Leaving resets the preference too
        controller.setIgnoreWait(true)
        controller.leave()
        assertFalse(controller.ignoreWait)
    }

    @Test
    fun `an item-change queue update while not playing derives the waiting state`() {
        // Play/next on the server send only this update (no StateUpdate): without the derived
        // Waiting, Ready is never due and the group stalls to its timeout
        for (reason in SyncPlayController.ITEM_CHANGE_REASONS) {
            val controller = joined()
            controller.onGroupUpdate(
                SyncPlayPlayQueueUpdate(groupId, queueUpdate(reason = reason, playing = false)),
                t0,
            )
            assertEquals("reason $reason", GroupStateType.WAITING, controller.groupState)
        }
        // The same change already playing, and a non-item-change update, derive nothing
        val playing = joined()
        playing.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(playing = true)),
            t0,
        )
        assertEquals(GroupStateType.IDLE, playing.groupState)
        val queued = joined()
        queued.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(reason = PlayQueueUpdateReason.QUEUE, playing = false)),
            t0,
        )
        assertEquals(GroupStateType.IDLE, queued.groupState)
    }

    @Test
    fun `starting a different item locally drops the old playlist item for reports`() {
        val controller = joined()
        controller.onLocalItemStarted(itemA)
        controller.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(item = itemA, playlistItem = playlistA)),
            t0,
        )
        assertEquals(playlistA, controller.readyRequest(at(t0), 0, isPlaying = false)?.playlistItemId)
        controller.onLocalItemStarted(itemB)
        assertNull(controller.currentPlaylistItemId)
        assertNull(controller.readyRequest(at(t0), 0, isPlaying = false))
        // Restarting the same item keeps the playlist item the group named
        controller.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(item = itemB, playlistItem = playlistB)),
            t0,
        )
        controller.onLocalItemStarted(itemB)
        assertEquals(playlistB, controller.currentPlaylistItemId)
    }

    @Test
    fun `a new playlist item is played here, the item already playing is left alone`() {
        val controller = joined()
        controller.onLocalItemStarted(itemA)
        val update = SyncPlayPlayQueueUpdate(groupId, queueUpdate(startMs = 5_000))
        assertEquals(
            SyncPlayAction.PlayItem(itemB, playlistB, 5_000, playing = false),
            controller.onGroupUpdate(update, t0, currentPositionMs = 42_000),
        )
        assertEquals(itemB, controller.currentItemId)
        assertEquals(playlistB, controller.currentPlaylistItemId)
        assertNull("same item, on position", controller.onGroupUpdate(update, t0, currentPositionMs = 5_400))
    }

    @Test
    fun `ready and buffering reports need the playlist item the group named`() {
        val controller = joined()
        assertNull(controller.readyRequest(at(t0), 1_000, isPlaying = false))
        controller.onLocalItemStarted(itemA)
        controller.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(item = itemA, playlistItem = playlistA)),
            t0,
        )
        val ready = controller.readyRequest(at(t0), 1_000, isPlaying = false)
        assertEquals(playlistA, ready?.playlistItemId)
        assertEquals(10_000_000L, ready?.positionTicks)
        val buffering = controller.bufferingRequest(at(t0), 2_500, isPlaying = true)
        assertEquals(25_000_000L, buffering?.positionTicks)
        assertTrue(buffering?.isPlaying == true)
    }

    @Test
    fun `ping is due first, then on the cadence`() {
        val controller = joined()
        assertTrue(controller.pingDue(t0))
        controller.notePing(t0)
        assertFalse(controller.pingDue(t0 + SyncPlayController.PING_INTERVAL_MS - 1))
        assertTrue(controller.pingDue(t0 + SyncPlayController.PING_INTERVAL_MS))
    }

    @Test
    fun `stop from the group stops here`() {
        val controller = joined()
        assertEquals(SyncPlayAction.Stop, controller.onCommand(command(SendCommandType.STOP), t0))
    }

    @Test
    fun `a command whose server time the SDK could not parse plays now at its position`() {
        val controller = joined()
        // The SDK serializer yields LocalDateTime.MIN for a timestamp it cannot parse; converting
        // that overflows, so the command must fall back to now at its own position, never throw
        val unparseable = SendCommand(
            groupId = groupId,
            playlistItemId = playlistA,
            `when` = LocalDateTime.MIN,
            positionTicks = SyncPlayController.msToTicks(10_000),
            command = SendCommandType.UNPAUSE,
            emittedAt = at(t0),
        )
        val action = controller.onCommand(unparseable, t0) as SyncPlayAction.PlayAt
        assertEquals(10_000L, action.positionMs)
        assertEquals(0L, action.delayMs)
        assertEquals(10_000L, action.expectedMs)
    }

    @Test
    fun `the group has a next or previous only inside its playlist`() {
        // What decides server-next vs local fallthrough in the player: a one-item group playlist
        // (this TV started the group alone) has no next for the server to broadcast
        val controller = joined()
        assertFalse(controller.groupHasNext)
        assertFalse(controller.groupHasPrevious)
        val items = listOf(itemA, itemB, UUID.randomUUID())
        val playlistIds = listOf(playlistA, playlistB, UUID.randomUUID())
        fun queueAt(index: Int) = PlayQueueUpdate(
            reason = PlayQueueUpdateReason.NEW_PLAYLIST,
            lastUpdate = at(t0),
            playlist = items.zip(playlistIds).map { (item, playlistItem) -> SyncPlayQueueItem(item, playlistItem) },
            playingItemIndex = index,
            startPositionTicks = 0,
            isPlaying = false,
            shuffleMode = GroupShuffleMode.SORTED,
            repeatMode = GroupRepeatMode.REPEAT_NONE,
        )
        controller.onGroupUpdate(SyncPlayPlayQueueUpdate(groupId, queueAt(0)), t0)
        assertTrue(controller.groupHasNext)
        assertFalse(controller.groupHasPrevious)
        controller.onGroupUpdate(SyncPlayPlayQueueUpdate(groupId, queueAt(1)), t0)
        assertTrue(controller.groupHasNext)
        assertTrue(controller.groupHasPrevious)
        controller.onGroupUpdate(SyncPlayPlayQueueUpdate(groupId, queueAt(2)), t0)
        assertFalse(controller.groupHasNext)
        assertTrue(controller.groupHasPrevious)
        // A single-item playlist, and no playlist at all, have neither direction
        controller.onGroupUpdate(SyncPlayPlayQueueUpdate(groupId, queueUpdate()), t0)
        assertFalse(controller.groupHasNext)
        assertFalse(controller.groupHasPrevious)
    }

    @Test
    fun `leaving or joining another group clears the current item a stale fetch holds`() {
        // The player's PlayItem stale guard compares the fetch's item against currentItemId:
        // if leave() kept it, a fetch landing after leaving would pass the guard and switch
        // the hidden player solo to the ex-group's item
        val controller = joined()
        controller.onGroupUpdate(
            SyncPlayPlayQueueUpdate(groupId, queueUpdate(item = itemB, playlistItem = playlistB)),
            t0,
        )
        assertEquals(itemB, controller.currentItemId)
        controller.leave()
        assertNull(controller.currentItemId)
        assertNull(controller.currentPlaylistItemId)
        // Joining a different group resets the last group's item the same way
        val other = joined()
        other.onGroupUpdate(
            SyncPlayPlayQueueUpdate(other.groupId!!, queueUpdate(item = itemB, playlistItem = playlistB)),
            t0,
        )
        assertEquals(itemB, other.currentItemId)
        other.onGroupJoined(GroupInfoDto(UUID.randomUUID(), "Other night", GroupStateType.IDLE, listOf("Jo"), at(t0)))
        assertNull(other.currentItemId)
    }

    @Test
    fun `ticks convert to milliseconds floored at zero`() {
        assertEquals(0L, SyncPlayController.ticksToMs(-10_000_000L))
        assertEquals(1_500L, SyncPlayController.ticksToMs(15_000_000L))
        assertEquals(15_000_000L, SyncPlayController.msToTicks(1_500))
    }
}
