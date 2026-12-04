package cloud.rawkoon.tv.jellyfin

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class JellyfinIdTest {
    @Test
    fun `an id is read with or without dashes, in either case`() {
        val uuid = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef")
        assertEquals(uuid, JellyfinSession.parseId("01234567-89ab-cdef-0123-456789abcdef"))
        assertEquals(uuid, JellyfinSession.parseId("0123456789abcdef0123456789abcdef"))
        assertEquals(uuid, JellyfinSession.parseId("01234567-89AB-CDEF-0123-456789ABCDEF"))
    }

    @Test
    fun `a malformed id is a typed error, not a crash deep in the session`() {
        for (bad in listOf("", "0123", "0123456789abcdef0123456789abcde", "0123456789abcdef0123456789abcdef0", "zz23456789abcdef0123456789abcdef")) {
            try {
                JellyfinSession.parseId(bad)
                fail("accepted \"$bad\"")
            } catch (e: InvalidJellyfinIdException) {
                assertEquals(bad, e.value)
            }
        }
    }
}
