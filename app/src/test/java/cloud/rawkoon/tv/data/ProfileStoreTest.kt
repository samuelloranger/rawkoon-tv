package cloud.rawkoon.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class ProfileStoreTest {
    private fun profile(id: String, name: String = "Alex", userId: String = "u-$id", lastUsed: Long = 0L, order: Int = 0) =
        Profile(id = id, name = name, jellyfinUrl = "https://jf.example", jellyfinUserId = userId, jellyfinToken = "t", lastUsed = lastUsed, order = order)

    private fun <T> withStore(block: (ProfileStore, File) -> T): T {
        val dir = createTempDirectory().toFile()
        return try {
            val file = File(dir, "profiles.json")
            block(ProfileStore(file), file)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `removing a PIN sticks`() = withStore { store, file ->
        val p = store.save(profile("a").withPin("1234"))
        assertTrue(p.hasPin)
        val cleared = store.save(p.withPin(null), keepPin = false)
        assertFalse(cleared.hasPin)
        assertFalse(ProfileStore(file).all().single().hasPin)
    }

    @Test
    fun `the default save keeps a PIN the caller did not touch`() = withStore { store, file ->
        val p = store.save(profile("a").withPin("1234"))
        store.save(p.copy(avatarTag = "tag"))
        val reread = ProfileStore(file).all().single()
        assertTrue(reread.hasPin)
        assertTrue(reread.checkPin("1234"))
        assertEquals("tag", reread.avatarTag)
    }

    @Test
    fun `clearing a PIN is persisted`() = withStore { store, file ->
        val p = store.save(profile("a").withPin("1234"))
        store.save(p.withPin(null), keepPin = false)
        assertFalse(ProfileStore(file).all().single().hasPin)
    }

    @Test
    fun `move reorders the tiles and the move persists`() = withStore { store, file ->
        store.save(profile("a", name = "A", lastUsed = 3))
        store.save(profile("b", name = "B", lastUsed = 2))
        store.save(profile("c", name = "C", lastUsed = 1))
        assertEquals(listOf("A", "B", "C"), store.all().map { it.name })
        assertTrue(store.move("c", -1))
        assertEquals(listOf("A", "C", "B"), store.all().map { it.name })
        assertEquals(listOf("A", "C", "B"), ProfileStore(file).all().map { it.name })
        // At each end: nothing to move past
        assertFalse(store.move("a", -1))
        assertFalse(store.move("b", 1))
    }

    @Test
    fun `a hand-made order wins, then lastUsed, then the name`() = withStore { store, file ->
        val profiles = listOf(
            profile("a", name = "Zoe", lastUsed = 90),
            profile("b", name = "Bea", lastUsed = 10),
            profile("c", name = "Cal", lastUsed = 5, order = -1),
        )
        file.writeText(ProfileStore.encode(profiles))
        assertEquals(listOf("Cal", "Zoe", "Bea"), store.all().map { it.name })
    }

    @Test
    fun `a new profile goes after the placed ones`() = withStore { store, _ ->
        store.save(profile("a"))
        val added = store.save(profile("b", userId = "u-b"))
        assertEquals(1, added.order)
    }

    @Test
    fun `order and avatar preset survive JSON, and an old file reads defaults`() {
        val original = profile("a", order = 4).copy(avatarPreset = 2)
        val decoded = ProfileStore.decode(ProfileStore.encode(listOf(original))).single()
        assertEquals(4, decoded.order)
        assertEquals(2, decoded.avatarPreset)

        val old = ProfileStore.decode("""[{"id":"x","name":"Old","jellyfinUrl":"https://jf.example","jellyfinUserId":"u","jellyfinToken":"t"}]""").single()
        assertEquals(0, old.order)
        assertNull(old.avatarPreset)
    }
}
