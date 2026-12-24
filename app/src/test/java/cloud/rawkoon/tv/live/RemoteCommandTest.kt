package cloud.rawkoon.tv.live

import java.util.UUID
import org.jellyfin.sdk.model.api.GeneralCommand
import org.jellyfin.sdk.model.api.GeneralCommandMessage
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.PlayCommand
import org.jellyfin.sdk.model.api.PlayMessage
import org.jellyfin.sdk.model.api.PlayRequest
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.PlaystateMessage
import org.jellyfin.sdk.model.api.PlaystateRequest
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SendCommandType
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupJoinedUpdate
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.GroupInfoDto
import org.jellyfin.sdk.model.api.GroupStateType
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteCommandTest {
    private fun play(vararg ids: UUID, start: Long? = null, command: PlayCommand = PlayCommand.PLAY_NOW, index: Int? = null) =
        PlayRequest(itemIds = ids.toList(), startPositionTicks = start, playCommand = command, controllingUserId = UUID.randomUUID(), startIndex = index)

    @Test
    fun `a socket message carries the command it came with`() {
        val playstate = PlaystateRequest(PlaystateCommand.PAUSE, null, null)
        assertEquals(RemoteCommand.Playstate(playstate), PlaystateMessage(playstate, UUID.randomUUID()).toRemoteCommand())

        val general = GeneralCommand(GeneralCommandType.VOLUME_UP, UUID.randomUUID(), emptyMap())
        assertEquals(RemoteCommand.General(general), GeneralCommandMessage(general, UUID.randomUUID()).toRemoteCommand())

        val play = play(UUID.randomUUID())
        assertEquals(RemoteCommand.Play(play), PlayMessage(play, UUID.randomUUID()).toRemoteCommand())
    }

    @Test
    fun `a syncplay command and group update arrive as remote commands`() {
        val now = LocalDateTime.of(2026, 1, 1, 12, 0)
        val send = SendCommand(UUID.randomUUID(), UUID.randomUUID(), now, 10_000_000L, SendCommandType.UNPAUSE, now)
        assertEquals(
            RemoteCommand.SyncPlayCommand(send),
            SyncPlayCommandMessage(send, UUID.randomUUID()).toRemoteCommand(),
        )

        val groupId = UUID.randomUUID()
        val info = GroupInfoDto(groupId, "Movie night", GroupStateType.IDLE, listOf("Alex"), now)
        val update = SyncPlayGroupJoinedUpdate(groupId, info)
        assertEquals(
            RemoteCommand.SyncPlayGroup(update),
            SyncPlayGroupUpdateMessage(update, UUID.randomUUID()).toRemoteCommand(),
        )
    }

    @Test
    fun `a command from another user still arrives, since an admin may control this TV`() {
        val request = PlaystateRequest(PlaystateCommand.PAUSE, null, UUID.randomUUID().toString())
        assertEquals(RemoteCommand.Playstate(request), PlaystateMessage(request, UUID.randomUUID()).toRemoteCommand())
    }

    @Test
    fun `a play request names the item at its index, first by default`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        assertEquals(first.toString(), play(first, second).remotePlaySpec()?.itemId)
        assertEquals(second.toString(), play(first, second, index = 1).remotePlaySpec()?.itemId)
    }

    @Test
    fun `a play request for anything but now is left alone`() {
        val id = UUID.randomUUID()
        for (command in listOf(PlayCommand.PLAY_NEXT, PlayCommand.PLAY_LAST, PlayCommand.PLAY_SHUFFLE, PlayCommand.PLAY_INSTANT_MIX)) {
            assertNull(command.name, play(id, command = command).remotePlaySpec())
        }
    }

    @Test
    fun `a play request with no item, or an index past the list, is ignored`() {
        assertNull(play().remotePlaySpec())
        assertNull(play(UUID.randomUUID(), index = 1).remotePlaySpec())
        assertNull((null as PlayRequest?).remotePlaySpec())
    }

    @Test
    fun `a play request carries its position and tracks`() {
        val mediaSource = UUID.randomUUID().toString()
        val request = PlayRequest(
            itemIds = listOf(UUID.randomUUID()),
            startPositionTicks = 25_000_000L,
            playCommand = PlayCommand.PLAY_NOW,
            controllingUserId = UUID.randomUUID(),
            audioStreamIndex = 2,
            subtitleStreamIndex = 3,
            mediaSourceId = mediaSource,
        )
        val spec = request.remotePlaySpec()
        assertEquals(2_500L, spec?.startMs)
        assertEquals(2, spec?.audioStreamIndex)
        assertEquals(3, spec?.subtitleStreamIndex)
        assertEquals(mediaSource, spec?.mediaSourceId)
    }

    @Test
    fun `a position before zero starts at the beginning`() {
        assertEquals(0L, ticksToMs(-10_000_000L))
        assertEquals(1_000L, ticksToMs(10_000_000L))
    }

    @Test
    fun `a session key changes with anything that makes the session another`() {
        val key = RemoteSessionKey("profile", "https://server", "token", "user", "device")
        assertEquals(key, RemoteSessionKey("profile", "https://server", "token", "user", "device"))
        for (other in listOf(
            key.copy(profileId = "another"),
            key.copy(serverUrl = "https://elsewhere"),
            key.copy(token = "renewed"),
            key.copy(userId = "someone"),
            key.copy(deviceId = "other-tv"),
        )) {
            assertNotEquals(key, other)
        }
    }
}
