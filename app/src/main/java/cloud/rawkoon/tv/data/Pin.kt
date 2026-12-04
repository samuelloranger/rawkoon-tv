package cloud.rawkoon.tv.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * A profile's PIN, hashed and checked. A four-digit PIN is a handful of tries for anyone with the
 * profiles file, so a plain SHA-256 (the first RawkoonTV's format) is stretched with PBKDF2; those
 * old hashes still verify and are replaced the first time their PIN is entered.
 *
 * Stored as `pbkdf2$iterations$salt$hash`, both byte strings in base64. [profileId] is still part
 * of the legacy format only: the salt is random now, so two profiles with the same PIN differ.
 */
object PinHash {
    private const val PREFIX = "pbkdf2"
    private const val ITERATIONS = 100_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    /** A ceiling on the file's word, so a hand-edited hash cannot make a check stall the main thread. */
    private const val MAX_ITERATIONS = 1_000_000

    fun hash(pin: String): String {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        return listOf(PREFIX, ITERATIONS.toString(), encode(salt), encode(derive(pin, salt, ITERATIONS))).joinToString(SEPARATOR)
    }

    /** Whether [pin] is [stored]'s PIN, in the current format or the legacy SHA-256 one. */
    fun verify(stored: String?, profileId: String, pin: String): Boolean {
        stored ?: return false
        if (!stored.startsWith("$PREFIX$")) return legacy(profileId, pin) == stored
        val parts = stored.split(SEPARATOR)
        if (parts.size != 4) return false
        val iterations = parts[1].toIntOrNull()?.takeIf { it in 1..MAX_ITERATIONS } ?: return false
        val salt = decode(parts[2]) ?: return false
        val expected = decode(parts[3]) ?: return false
        return MessageDigest.isEqual(derive(pin, salt, iterations), expected)
    }

    /** True for a hash made by the old format or with fewer rounds: a correct PIN is hashed again. */
    fun needsUpgrade(stored: String?): Boolean {
        stored ?: return false
        val parts = stored.split(SEPARATOR)
        if (parts.firstOrNull() != PREFIX) return true
        return (parts.getOrNull(1)?.toIntOrNull() ?: 0) < ITERATIONS
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** The first RawkoonTV's format, salted with the profile id (a random salt would have changed it mid-check). */
    fun legacy(profileId: String, pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("rawkoon-pin:$profileId:$pin".toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decode(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text) }.getOrNull()

    private const val SEPARATOR = "$"
}

/**
 * The pause after wrong PINs, so four digits are not brute-forceable from the remote. Persisted by
 * [PinScreen] in the preferences, as the number of wrong tries and the instant the next try is
 * allowed: a screen recreated during the wait keeps it.
 */
object PinThrottle {
    /** The waits after the third, fourth and later wrong tries. */
    private val DELAYS = listOf(2_000L, 5_000L, 15_000L)

    /** How long to refuse the next try after [failures] wrong ones: none for the first three. */
    fun cooldownMs(failures: Int): Long = when {
        failures < 3 -> 0L
        else -> DELAYS[(failures - 3).coerceAtMost(DELAYS.lastIndex)]
    }

    fun failuresKey(profileId: String) = "pin:failures:$profileId"

    fun blockedKey(profileId: String) = "pin:blocked_until:$profileId"
}
