package cloud.rawkoon.tv.playback

import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.PlaystateCommand

/**
 * What this TV tells Jellyfin it can be asked to do, and what the socket listens for. Only what is
 * implemented is advertised: a command the TV ignores would show as a dead button in every other
 * Jellyfin app. TAKE_SCREENSHOT is left out because the DTO flow has nowhere to send a capture.
 * PLAY/PLAY_STATE are left out too: playback arrives as [PlaystateCommand] playstate messages,
 * which this app listens to in their own collector.
 */
object RemoteCapabilities {
    /** Every playstate command: the player implements each one, previous track through episode history. */
    val playstateCommands: Set<PlaystateCommand> = PlaystateCommand.entries.toSet()

    val generalCommands: List<GeneralCommandType> = listOf(
        GeneralCommandType.TOGGLE_OSD,
        GeneralCommandType.VOLUME_UP,
        GeneralCommandType.VOLUME_DOWN,
        GeneralCommandType.MUTE,
        GeneralCommandType.UNMUTE,
        GeneralCommandType.TOGGLE_MUTE,
        GeneralCommandType.SET_AUDIO_STREAM_INDEX,
        GeneralCommandType.SET_SUBTITLE_STREAM_INDEX,
        GeneralCommandType.DISPLAY_MESSAGE,
        GeneralCommandType.GO_HOME,
        GeneralCommandType.GO_TO_SEARCH,
        GeneralCommandType.SELECT,
        GeneralCommandType.BACK,
    )

    val playableMediaTypes: List<MediaType> = listOf(MediaType.VIDEO)
}
