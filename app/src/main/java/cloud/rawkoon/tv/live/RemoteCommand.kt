package cloud.rawkoon.tv.live

import cloud.rawkoon.tv.jellyfin.JellyfinSession
import org.jellyfin.sdk.model.api.GeneralCommand
import org.jellyfin.sdk.model.api.GeneralCommandMessage
import org.jellyfin.sdk.model.api.GroupUpdate
import org.jellyfin.sdk.model.api.OutboundWebSocketMessage
import org.jellyfin.sdk.model.api.PlayCommand
import org.jellyfin.sdk.model.api.PlayMessage
import org.jellyfin.sdk.model.api.PlayRequest
import org.jellyfin.sdk.model.api.PlaystateMessage
import org.jellyfin.sdk.model.api.PlaystateRequest
import org.jellyfin.sdk.model.api.SendCommand
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage

/**
 * What another Jellyfin app asked this TV to do over the socket: change the playstate of what it
 * plays, press a device key (volume, back, search), or play an item. Kept as the SDK's own request
 * types, so a field the app doesn't use is still there for the page that does.
 */
sealed interface RemoteCommand {
    data class Playstate(val request: PlaystateRequest) : RemoteCommand
    data class General(val command: GeneralCommand) : RemoteCommand
    data class Play(val request: PlayRequest) : RemoteCommand

    /** A SyncPlay group member's play/pause/seek/stop, timed by the server for everyone. */
    data class SyncPlayCommand(val command: SendCommand) : RemoteCommand

    /** Someone joined or left, the group paused, or its playlist moved to another item. */
    data class SyncPlayGroup(val update: GroupUpdate) : RemoteCommand
}

/**
 * Which session a command was delivered for. Every delivery carries the key it was read with, and
 * a page only takes it when its own session still matches: a command that arrived just before a
 * profile switch must not land on the next profile's page.
 */
data class RemoteSessionKey(
    val profileId: String,
    val serverUrl: String,
    val token: String,
    val userId: String,
    val deviceId: String,
)

/** The key of the session this page is showing. */
fun JellyfinSession.remoteKey(): RemoteSessionKey = RemoteSessionKey(
    profileId = profile.id,
    serverUrl = profile.jellyfinUrl,
    token = profile.jellyfinToken,
    userId = userId.toString(),
    deviceId = api.deviceInfo.id,
)

/**
 * The command a socket message carries; null for anything else the socket delivers. A message
 * without a payload is not a command.
 *
 * No user check: a command from an admin account is Jellyfin's own "control another session", and
 * the server already targeted this TV's controller before sending it.
 */
fun OutboundWebSocketMessage.toRemoteCommand(): RemoteCommand? = when (this) {
    is PlaystateMessage -> data?.let(RemoteCommand::Playstate)
    is GeneralCommandMessage -> data?.let(RemoteCommand::General)
    is PlayMessage -> data?.let(RemoteCommand::Play)
    is SyncPlayCommandMessage -> data?.let(RemoteCommand::SyncPlayCommand)
    is SyncPlayGroupUpdateMessage -> data?.let(RemoteCommand::SyncPlayGroup)
    else -> null
}

/**
 * What a Jellyfin "Play on" asks for: one item and where to start. The app plays one item at a
 * time and has no queue, so only PLAY_NOW is taken; a next, last, shuffle or instant mix request
 * is left alone rather than approximated.
 */
data class RemotePlaySpec(
    val itemId: String,
    val startPositionTicks: Long?,
    val audioStreamIndex: Int?,
    val subtitleStreamIndex: Int?,
    val mediaSourceId: String?,
) {
    /** Where to start, in milliseconds; null to keep the item's own resume point. */
    val startMs: Long? get() = startPositionTicks?.let(::ticksToMs)
}

/**
 * The item and start a Play request stands for; null when it asks for something this player can't
 * do. A server may expand one episode into the list after it: [PlayRequest.startIndex] names the
 * one meant, defaulting to the first.
 */
fun PlayRequest?.remotePlaySpec(): RemotePlaySpec? {
    val request = this ?: return null
    if (request.playCommand != PlayCommand.PLAY_NOW) return null
    val id = request.itemIds.orEmpty().getOrNull(request.startIndex ?: 0) ?: return null
    return RemotePlaySpec(
        itemId = id.toString(),
        startPositionTicks = request.startPositionTicks,
        audioStreamIndex = request.audioStreamIndex,
        subtitleStreamIndex = request.subtitleStreamIndex,
        mediaSourceId = request.mediaSourceId,
    )
}

/** Ticks (100 ns) to milliseconds, floored at 0: a negative position is the start. */
internal fun ticksToMs(ticks: Long): Long = (ticks / 10_000L).coerceAtLeast(0L)
