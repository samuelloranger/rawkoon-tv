package cloud.rawkoon.tv.data

import org.json.JSONObject
import java.util.UUID

/**
 * One person on this TV: a Jellyfin session and, when they signed in through Rawkoon, the
 * Rawkoon session that handed it over. Profiles come from sign-ins (or the one-time import from
 * the first RawkoonTV), never from a list in the code.
 */
data class Profile(
    val id: String,
    val name: String,
    val jellyfinUrl: String,
    val jellyfinUserId: String,
    val jellyfinToken: String,
    val avatarTag: String? = null,
    val rawkoonUrl: String? = null,
    val rawkoonToken: String? = null,
    val rawkoonUserId: String? = null,
    /** Whether the Rawkoon account administers shelves; null until a bootstrap says. */
    val rawkoonAdmin: Boolean? = null,
    val pinHash: String? = null,
    val lastUsed: Long = 0L,
    /** Where the person put this tile by hand; ties fall back to [lastUsed] then the name. */
    val order: Int = 0,
    /**
     * A local avatar choice (an index into the presets the picker offers), on top of the Jellyfin
     * picture. Null means the server's picture, or the name's initial when it has none. Local on
     * purpose: a chosen avatar is not uploaded to Jellyfin.
     */
    val avatarPreset: Int? = null,
) {
    val hasPin: Boolean get() = pinHash != null

    fun checkPin(pin: String) = PinHash.verify(pinHash, id, pin)

    fun withPin(pin: String?) = copy(pinHash = pin?.takeIf { it.isNotEmpty() }?.let(PinHash::hash))

    /** Same Jellyfin account on the same server: signing in again updates it instead of adding a twin. */
    fun sameAccount(other: Profile) =
        jellyfinUserId.equals(other.jellyfinUserId, ignoreCase = true) && sameUrl(jellyfinUrl, other.jellyfinUrl)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("jellyfinUrl", jellyfinUrl)
        .put("jellyfinUserId", jellyfinUserId)
        .put("jellyfinToken", jellyfinToken)
        .putOpt("avatarTag", avatarTag)
        .putOpt("rawkoonUrl", rawkoonUrl)
        .putOpt("rawkoonToken", rawkoonToken)
        .putOpt("rawkoonUserId", rawkoonUserId)
        .putOpt("rawkoonAdmin", rawkoonAdmin)
        .putOpt("pinHash", pinHash)
        .put("lastUsed", lastUsed)
        .put("order", order)
        .putOpt("avatarPreset", avatarPreset)

    companion object {
        fun newId(): String = UUID.randomUUID().toString()

        fun fromJson(json: JSONObject) = Profile(
            id = json.getString("id"),
            name = json.getString("name"),
            jellyfinUrl = json.getString("jellyfinUrl"),
            jellyfinUserId = json.getString("jellyfinUserId"),
            jellyfinToken = json.getString("jellyfinToken"),
            avatarTag = json.optStringOrNull("avatarTag"),
            rawkoonUrl = json.optStringOrNull("rawkoonUrl"),
            rawkoonToken = json.optStringOrNull("rawkoonToken"),
            rawkoonUserId = json.optStringOrNull("rawkoonUserId"),
            rawkoonAdmin = if (json.has("rawkoonAdmin")) json.optBoolean("rawkoonAdmin") else null,
            pinHash = json.optStringOrNull("pinHash"),
            lastUsed = json.optLong("lastUsed"),
            // Absent in files written before profiles could be moved: their place comes from lastUsed
            order = json.optIntOrNull("order") ?: 0,
            avatarPreset = json.optIntOrNull("avatarPreset"),
        )

        fun sameUrl(a: String, b: String) = a.trim().trimEnd('/').equals(b.trim().trimEnd('/'), ignoreCase = true)
    }
}

/**
 * The profile to open without asking "Who's watching?": the only one, when [skip] is on and it
 * has no PIN. With a PIN, or no profile or several, the picker shows as usual.
 */
fun profileToAutoOpen(profiles: List<Profile>, skip: Boolean): Profile? =
    profiles.singleOrNull()?.takeIf { skip && !it.hasPin }
