package cloud.rawkoon.tv.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import java.time.ZonedDateTime
import java.util.Locale

/**
 * The first RawkoonTV (same app id, same signing key) kept its Jellyfin users in a Room
 * database and its one Rawkoon session in a DataStore file. On the first launch after the
 * update, those become profiles, so nobody has to sign in again. Runs once; the old files are
 * left in place and never read again.
 */
object LegacyImport {
    /** A user row from the old database. */
    data class OldUser(
        val id: String,
        val name: String,
        val token: String,
        val pin: String?,
        val serverUrl: String,
        val lastUsed: Long,
    )

    /** The fields of the old Rawkoon settings that matter here. */
    data class OldRawkoon(val url: String, val token: String, val userName: String, val userId: String)

    /**
     * Marked done once the old data was read, or turned out corrupt or from another schema: a damaged
     * file that retrying can never read would otherwise be looked at on every launch, and signing in
     * again is the fallback. A database that was only locked, unreadable or on a medium that came back
     * later leaves it unmarked, so the next launch tries again; so does a failure writing the profiles.
     */
    fun run(context: Context, store: ProfileStore): Int {
        val prefs = Prefs.of(context)
        if (prefs.getBoolean(DONE, false)) return 0
        val old = when (val read = readOld(context)) {
            is OldRead.Found -> read
            OldRead.Retry -> return 0
        }
        val profiles = toProfiles(old.users, old.rawkoon)
        val saved = runCatching {
            old.rawkoon?.url?.takeIf { it.isNotBlank() }?.let { Prefs.setRawkoonUrl(context, it) }
            profiles.forEach { store.save(it) }
        }.isSuccess
        if (saved) prefs.edit().putBoolean(DONE, true).apply()
        return if (saved) profiles.size else 0
    }

    /** What reading the old files gave: their content, or a reason to try again on the next launch. */
    private sealed interface OldRead {
        data class Found(val users: List<OldUser>, val rawkoon: OldRawkoon?) : OldRead

        /** The database was locked, unreadable or on a volume that may come back: not the file's fault. */
        data object Retry : OldRead
    }

    private fun readOld(context: Context): OldRead {
        val users = when (val read = readUsers(context.getDatabasePath("wholphin"))) {
            is UsersRead.Users -> read.users
            UsersRead.Retry -> return OldRead.Retry
        }
        val rawkoon = File(context.filesDir, "datastore/rawkoon_settings.pb").takeIf { it.isFile }
            ?.let { runCatching { parseRawkoon(it.readBytes()) }.getOrNull() }
        return OldRead.Found(users, rawkoon)
    }

    /** The old database's users, or [UsersRead.Retry] when it couldn't be read this time. */
    private sealed interface UsersRead {
        data class Users(val users: List<OldUser>) : UsersRead

        data object Retry : UsersRead
    }

    private fun readUsers(file: File): UsersRead {
        if (!file.isFile) return UsersRead.Users(emptyList())
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    "select u.id, u.name, u.accessToken, u.pin, u.lastUsed, s.url from users u " +
                        "join servers s on s.id = u.serverId where u.accessToken is not null and u.accessToken != ''",
                    null,
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            add(
                                OldUser(
                                    id = c.getString(0),
                                    name = c.getString(1) ?: "",
                                    token = c.getString(2),
                                    pin = c.getString(3)?.takeIf { it.isNotBlank() },
                                    serverUrl = c.getString(5),
                                    lastUsed = parseTime(c.getString(4)),
                                ),
                            )
                        }
                    }
                }.let(UsersRead::Users)
            }
        } catch (e: SQLiteException) {
            // Another schema or a damaged file has nothing to import, ever; a lock or a missing
            // volume is worth another try, so only the messages that mean the former mark it done
            if (isDamagedDatabase(e.message)) UsersRead.Users(emptyList()) else UsersRead.Retry
        } catch (e: Exception) {
            // SQLite fields a locked file's error as InvalidOperationException on some systems, and an
            // IO error says nothing about the file's content: ask again next launch
            UsersRead.Retry
        }
    }

    /**
     * One profile per old user. The Rawkoon session goes to the user with the same name, or to the
     * only user when there is one; with several users and no name match it is left out rather than
     * handed to the wrong person.
     */
    fun toProfiles(users: List<OldUser>, rawkoon: OldRawkoon?): List<Profile> {
        val session = rawkoon?.takeIf { it.token.isNotBlank() && it.url.isNotBlank() }
        val owner = session?.let { s ->
            users.firstOrNull { it.name.equals(s.userName, ignoreCase = true) } ?: users.singleOrNull()
        }
        return users.sortedByDescending { it.lastUsed }.map { user ->
            val id = Profile.newId()
            val base = Profile(
                id = id,
                name = user.name,
                jellyfinUrl = user.serverUrl.trimEnd('/'),
                jellyfinUserId = user.id.replace("-", "").lowercase(),
                jellyfinToken = user.token,
                lastUsed = user.lastUsed,
            )
            val withRawkoon = if (user === owner && session != null) {
                base.copy(rawkoonUrl = session.url, rawkoonToken = session.token, rawkoonUserId = session.userId.ifBlank { null })
            } else {
                base
            }
            withRawkoon.withPin(user.pin)
        }
    }

    private fun parseTime(text: String?): Long =
        text?.let { runCatching { ZonedDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: 0L

    /**
     * Reads the old settings' protobuf by hand (fields 1 url, 2 token, 3 user name, 5 user id), so
     * the app needs no protobuf library for a file it reads once.
     */
    fun parseRawkoon(bytes: ByteArray): OldRawkoon {
        val strings = HashMap<Int, String>()
        var i = 0
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                val b = bytes[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        while (i < bytes.size) {
            val key = varint()
            val field = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> varint()
                1 -> i += 8
                2 -> {
                    val length = varint().toInt()
                    if (field !in strings) strings[field] = String(bytes, i, length, Charsets.UTF_8)
                    i += length
                }
                5 -> i += 4
                else -> break
            }
        }
        return OldRawkoon(strings[1].orEmpty(), strings[2].orEmpty(), strings[3].orEmpty(), strings[5].orEmpty())
    }

    private const val DONE = "legacy:imported"
}

/**
 * True when a SQLite error says the file itself is unusable — not a database, encrypted, or missing
 * the old tables — so importing from it again can never succeed. A lock, a permission error or a
 * volume that isn't mounted yet says nothing about the content and must be retried.
 */
internal fun isDamagedDatabase(message: String?): Boolean {
    val text = message?.lowercase(Locale.ROOT) ?: return false
    return "not a database" in text || "file is encrypted" in text || "no such table" in text || "no such column" in text
}
