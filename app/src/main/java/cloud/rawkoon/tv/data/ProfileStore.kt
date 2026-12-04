package cloud.rawkoon.tv.data

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The saved profiles, in the order the person put them (then the one used most recently first).
 * Used from the main thread; the file is tiny. An unreadable file is moved aside to `<name>.bad`
 * rather than overwritten by the next save.
 */
class ProfileStore(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, "profiles.json"))

    private var cache: List<Profile>? = null

    @Synchronized
    fun all(): List<Profile> = cache ?: read().sortedWith(DISPLAY_ORDER).also { cache = it }

    fun get(id: String): Profile? = all().firstOrNull { it.id == id }

    /** The one used most recently, whatever its place in the list; it gets the focus on "Who's watching?". */
    fun lastUsed(): Profile? = all().maxByOrNull { it.lastUsed }?.takeIf { it.lastUsed > 0 }

    /**
     * Adds [profile], or updates the profile for the same account, keeping its id, place and PIN.
     * [keepPin] false takes the profile's own PIN (or its absence) as the answer: removing a PIN
     * would otherwise be undone by the stored one coming back.
     */
    @Synchronized
    fun save(profile: Profile, keepPin: Boolean = true): Profile {
        val list = all()
        val existing = list.firstOrNull { it.id == profile.id || it.sameAccount(profile) }
        val saved = if (existing == null) {
            // A new profile goes after the ones already placed, so it cannot jump a hand-made order
            profile.copy(order = (list.maxOfOrNull { it.order } ?: -1) + 1)
        } else {
            profile.copy(
                id = existing.id,
                // The place is the stored one: only move() changes it
                order = existing.order,
                pinHash = if (keepPin) profile.pinHash ?: existing.pinHash else profile.pinHash,
            )
        }
        write(if (existing == null) list + saved else list.map { if (it.id == existing.id) saved else it })
        return saved
    }

    @Synchronized
    fun markUsed(id: String) = write(all().map { if (it.id == id) it.copy(lastUsed = System.currentTimeMillis()) else it })

    @Synchronized
    fun remove(id: String) = write(all().filterNot { it.id == id })

    /**
     * Moves [id] [delta] places in the shown order, renumbering every place so the move survives a
     * later lastUsed change. False when there is nothing to move it past.
     */
    @Synchronized
    fun move(id: String, delta: Int): Boolean {
        val list = all()
        val from = list.indexOfFirst { it.id == id }
        if (from < 0) return false
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return false
        val moved = list.toMutableList().apply { add(to, removeAt(from)) }
        write(moved.mapIndexed { index, profile -> profile.copy(order = index) })
        return true
    }

    private fun read(): List<Profile> {
        if (!file.exists()) return emptyList()
        return try {
            val text = file.readText()
            val (profiles, dropped) = decodeCounting(text)
            // Entries that no longer parse would vanish on the next write: keep the original
            if (dropped > 0) file.copyTo(File(file.path + ".bad"), overwrite = true)
            profiles
        } catch (e: Exception) {
            val bad = File(file.path + ".bad")
            bad.delete()
            file.renameTo(bad)
            emptyList()
        }
    }

    private fun write(list: List<Profile>) {
        // The in-memory list is what the next read expects: kept in display order
        val ordered = list.sortedWith(DISPLAY_ORDER)
        val tmp = File(file.path + ".tmp")
        // Synced before the rename: a power cut then leaves the old file or the new one, never an empty one
        FileOutputStream(tmp).use {
            it.write(encode(ordered).toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // Only once the file is really there: a failed write must leave the cache as the last
        // saved state, not claim a change the next launch will not find
        cache = ordered
    }

    companion object {
        /** Hand-placed first, then the most recently used, then the name: stable and predictable. */
        private val DISPLAY_ORDER: Comparator<Profile> = compareBy<Profile> { it.order }
            .thenByDescending { it.lastUsed }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }

        fun encode(list: List<Profile>): String = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()

        fun decode(text: String): List<Profile> = decodeCounting(text).first

        /** The profiles that parse, and how many elements did not. */
        fun decodeCounting(text: String): Pair<List<Profile>, Int> {
            val array = JSONArray(text)
            val profiles = (0 until array.length()).mapNotNull { runCatching { Profile.fromJson(array.getJSONObject(it)) }.getOrNull() }
            return profiles to array.length() - profiles.size
        }
    }
}
