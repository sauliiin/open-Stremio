package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.mapper.buildDetailEntity
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.network.dto.MdbIdsDto
import com.mdblisthub.tv.core.network.dto.MdbInfoDto
import com.mdblisthub.tv.core.network.dto.MdbRatingDto
import com.mdblisthub.tv.core.network.dto.OmdbDto
import com.mdblisthub.tv.core.network.dto.TmdbDetailDto
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeRatingsTest {
    private val item = MediaItem(12, MediaType.SHOW, "Series", imdbId = "tt123", score = 92)
    private val omdb = OmdbDto(response = "True", imdbRating = "6.4")
    private val other = MdbRatingDto(source = "tomatoes", value = 88.0)

    @Test
    fun usesTheDetailDisplayEvenWhenTheNormalizedScoreDiffers() = runBlocking {
        val info = MdbInfoDto(ratings = listOf(other, MdbRatingDto(source = "imdb", value = 7.3, score = 71.0)))
        val detail = buildDetailEntity(item.type, item.tmdbId, TmdbDetailDto(voteAverage = 9.2), info, omdb, 0)
        val result = fetchHomeImdb(item, { type, id ->
            assertEquals(item.type, type)
            assertEquals(item.tmdbId, id)
            info
        }, { throw AssertionError("Unnecessary OMDb request") })
        assertEquals("7,3", result)
        assertEquals(detail.ratings.single { it.key == "imdb" }.display, result)
    }

    @Test
    fun missingImdbUsesOmdbAndTheIdReturnedByMdblist() = runBlocking {
        val info = MdbInfoDto(ids = MdbIdsDto(imdb = "tt456"), ratings = listOf(other))
        val result = fetchHomeImdb(item.copy(imdbId = null), { _, _ -> info }) { id ->
            assertEquals("tt456", id)
            omdb
        }
        assertEquals("6,4", result)
    }

    @Test
    fun mdblistFailureStillAllowsOmdb() = runBlocking {
        val result = fetchHomeImdb(item, { _, _ -> throw IOException() }) { id ->
            assertEquals(item.imdbId, id)
            omdb
        }
        assertEquals("6,4", result)
    }

    @Test
    fun neverSubstitutesAnotherRatingOrTheCatalogScore() = runBlocking {
        val info = MdbInfoDto(ratings = listOf(other, MdbRatingDto(source = "imdb", value = null)))
        assertNull(fetchHomeImdb(item, { _, _ -> info }) { omdb.copy(imdbRating = "N/A") })
        assertNull(fetchHomeImdb(item, { _, _ -> null }) { throw IOException() })
    }

    @Test(expected = CancellationException::class)
    fun cancelledRequestsDoNotStartTheFallback() {
        runBlocking {
            fetchHomeImdb(item, { _, _ -> throw CancellationException() }) { throw AssertionError() }
        }
    }
}
