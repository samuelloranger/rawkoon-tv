package cloud.rawkoon.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class CoveredPagesTest {
    private val focusability = mutableMapOf("home" to 1)
    private val pages = CoveredPages<String>({ focusability.getValue(it) }, { page, value -> focusability[page] = value }, blocked = 9)

    @Test
    fun coveringTwiceStillRestoresWhatThePageHad() {
        pages.cover("home")
        pages.cover("home")
        assertEquals(9, focusability["home"])
        pages.uncover("home")
        assertEquals(1, focusability["home"])
    }

    @Test
    fun uncoveringAPageNeverCoveredLeavesIt() {
        pages.uncover("home")
        assertEquals(1, focusability["home"])
    }
}
