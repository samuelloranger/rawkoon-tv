package cloud.rawkoon.tv.playback

import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCapabilitiesTest {
    @Test
    fun `the TV plays video and says so`() {
        assertEquals(listOf(MediaType.VIDEO), RemoteCapabilities.playableMediaTypes)
    }

    @Test
    fun `the advertised general commands are exactly the ones the app handles`() {
        assertEquals(
            setOf(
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
            ),
            RemoteCapabilities.generalCommands.toSet(),
        )
        // A duplicate would advertise twice; the set above would hide it
        assertEquals(13, RemoteCapabilities.generalCommands.size)
    }

    @Test
    fun `commands with nothing behind them are not advertised`() {
        for (name in listOf(
            GeneralCommandType.TAKE_SCREENSHOT,
            GeneralCommandType.SEND_STRING,
            GeneralCommandType.SET_VOLUME,
            GeneralCommandType.PLAY,
            GeneralCommandType.PLAY_STATE,
            GeneralCommandType.PLAY_NEXT,
        )) {
            assertFalse(name.name, name in RemoteCapabilities.generalCommands)
        }
    }

    @Test
    fun `every playstate command is listened for, previous track included`() {
        assertEquals(PlaystateCommand.entries.toSet(), RemoteCapabilities.playstateCommands)
        assertTrue(PlaystateCommand.PREVIOUS_TRACK in RemoteCapabilities.playstateCommands)
    }
}
