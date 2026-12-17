package cloud.rawkoon.tv.jellyfin

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ExtraType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class ExtrasTest {
    private val images = ImageUrls("https://jellyfin.example")
    private val parentId = UUID.fromString("11111111-1111-1111-1111-111111111111")

    private fun extra(
        id: String,
        name: String,
        type: BaseItemKind = BaseItemKind.VIDEO,
        mediaType: MediaType = MediaType.VIDEO,
        sources: List<MediaSourceInfo>? = null,
    ) = BaseItemDto(
        id = UUID.fromString(id),
        name = name,
        type = type,
        mediaType = mediaType,
        mediaSources = sources,
        extraType = ExtraType.FEATURETTE,
        runTimeTicks = 12L * 600_000_000L,
    )

    @Test
    fun `extras map to ordinary items in the server's order`() {
        val dtos = listOf(
            extra("22222222-2222-2222-2222-222222222222", "Behind the scenes"),
            extra("33333333-3333-3333-3333-333333333333", "Deleted scene"),
        )

        val items = playableExtras(parentId, dtos, images)

        assertEquals(listOf("Behind the scenes", "Deleted scene"), items.map { it.title })
        assertEquals(listOf("22222222-2222-2222-2222-222222222222", "33333333-3333-3333-3333-333333333333"), items.map { it.id })
        assertEquals(12, items[0].runtimeMinutes)
        assertEquals(MediaItem.Kind.OTHER, items[0].kind)
    }

    @Test
    fun `a title without extras has none`() {
        assertEquals(emptyList<MediaItem>(), playableExtras(parentId, emptyList(), images))
    }

    @Test
    fun `a non-video extra does not drop the others`() {
        val themeSong = extra("55555555-5555-5555-5555-555555555555", "Theme song", mediaType = MediaType.AUDIO)
        val untyped = extra("77777777-7777-7777-7777-777777777777", "Outtakes", mediaType = MediaType.UNKNOWN)
        val playable = extra("66666666-6666-6666-6666-666666666666", "Interview")

        val items = playableExtras(parentId, listOf(themeSong, untyped, playable), images)

        assertEquals(listOf("Outtakes", "Interview"), items.map { it.title })
    }

    @Test
    fun `the title itself and a server-built placeholder are not extras`() {
        val itself = extra(parentId.toString(), "The film")
        val placeholder = extra("00000000-0000-0000-0000-000000000000", "Ghost")

        assertEquals(emptyList<MediaItem>(), playableExtras(parentId, listOf(itself, placeholder), images))
    }
}
