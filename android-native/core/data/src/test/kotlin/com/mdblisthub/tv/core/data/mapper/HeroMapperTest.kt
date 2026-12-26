package com.mdblisthub.tv.core.data.mapper

import com.mdblisthub.tv.core.model.CardArtwork
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.network.dto.TmdbDetailDto
import com.mdblisthub.tv.core.network.dto.TmdbNamedDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeroMapperTest {
    private val item = MediaItem(tmdbId = 7, type = MediaType.MOVIE, title = "Card")
    private val tmdb = TmdbDetailDto(
        id = 7,
        title = "Title",
        overview = "Synopsis",
        backdropPath = "/back.jpg",
        releaseDate = "2024-05-01",
        runtime = 120,
        genres = listOf(TmdbNamedDto(1, "Drama")),
    )

    /** Any difference here would make the hero redraw when the full detail lands. */
    @Test
    fun `full detail draws the same hero as the lightweight lookup`() {
        val light = buildCardArtwork(7, tmdb, landscapeUrl = null, fallbackBackdropUrl = null)
            .toHeroDetail(item, 7)
        val entity = buildDetailEntity(MediaType.MOVIE, 7, tmdb, info = null, omdb = null, now = 0)

        assertEquals(light, entity.toHeroDetail(item))
        assertEquals(light, entity.toCardArtwork(null).toHeroDetail(item, 7))
        assertEquals("Synopsis", light?.overview)
        assertEquals(listOf("Drama"), light?.genres)
        assertEquals(120, light?.runtimeMinutes)
    }

    @Test
    fun `a failed lookup has no hero`() {
        assertNull(CardArtwork(tmdbId = 7).toHeroDetail(item, 7))
    }
}
