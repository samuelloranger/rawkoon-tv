package cloud.rawkoon.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinTest {
    private val profileId = "p1"

    @Test
    fun `a new hash is pbkdf2 with a random salt and the right PIN verifies`() {
        val stored = PinHash.hash("2580")
        assertTrue(stored.startsWith("pbkdf2\$100000\$"))
        assertTrue(PinHash.verify(stored, profileId, "2580"))
        assertFalse(PinHash.verify(stored, profileId, "0000"))
        assertNotEquals(stored, PinHash.hash("2580"))
    }

    @Test
    fun `a legacy sha256 hash still verifies and asks for an upgrade`() {
        val legacy = PinHash.legacy(profileId, "4321")
        assertTrue(PinHash.verify(legacy, profileId, "4321"))
        assertFalse(PinHash.verify(legacy, profileId, "1234"))
        assertTrue(PinHash.needsUpgrade(legacy))
    }

    @Test
    fun `a current hash needs no upgrade, and a damaged one verifies nothing`() {
        val stored = PinHash.hash("2580")
        assertFalse(PinHash.needsUpgrade(stored))
        assertFalse(PinHash.needsUpgrade(null))
        assertFalse(PinHash.verify("pbkdf2\$abc\$AA==\$AA==", profileId, "2580"))
        assertFalse(PinHash.verify("pbkdf2\$99999999\$AA==\$AA==", profileId, "2580"))
        assertFalse(PinHash.verify("pbkdf2\$1\$not base64!\$AA==", profileId, "2580"))
        assertFalse(PinHash.verify(null, profileId, "2580"))
    }

    @Test
    fun `a legacy PIN rehashed under the same id still verifies`() {
        val legacy = PinHash.legacy(profileId, "4321")
        val upgraded = PinHash.hash("4321")
        assertFalse(PinHash.needsUpgrade(upgraded))
        assertTrue(PinHash.verify(upgraded, profileId, "4321"))
        assertNotEquals(legacy, upgraded)
    }

    @Test
    fun `the throttle waits only after the third wrong try and then grows`() {
        assertEquals(0L, PinThrottle.cooldownMs(0))
        assertEquals(0L, PinThrottle.cooldownMs(3 - 1))
        assertEquals(2_000L, PinThrottle.cooldownMs(3))
        assertEquals(5_000L, PinThrottle.cooldownMs(4))
        assertEquals(15_000L, PinThrottle.cooldownMs(5))
        assertEquals(15_000L, PinThrottle.cooldownMs(99))
    }
}
