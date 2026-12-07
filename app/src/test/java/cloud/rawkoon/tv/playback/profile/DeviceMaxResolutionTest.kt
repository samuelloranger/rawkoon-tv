package cloud.rawkoon.tv.playback.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceMaxResolutionTest {
    @Test
    fun `a software decoder never raises what the hardware decodes`() {
        assertEquals(
            1920 to 1080,
            largestPicture(hardware = listOf(1920 to 1080), software = listOf(3840 to 2160)),
        )
    }

    @Test
    fun `with no hardware decoder the software one is the answer`() {
        assertEquals(
            3840 to 2160,
            largestPicture(hardware = emptyList(), software = listOf(3840 to 2160)),
        )
    }

    @Test
    fun `the largest hardware decoder wins`() {
        assertEquals(
            3840 to 2160,
            largestPicture(hardware = listOf(1920 to 1080, 3840 to 2160), software = listOf(7680 to 4320)),
        )
    }

    @Test
    fun `width and height are each the largest one reported`() {
        assertEquals(
            3840 to 2160,
            largestPicture(hardware = listOf(3840 to 1080, 1920 to 2160), software = emptyList()),
        )
    }

    @Test
    fun `no decoder of either kind reports nothing`() {
        assertEquals(0 to 0, largestPicture(hardware = emptyList(), software = emptyList()))
    }
}
