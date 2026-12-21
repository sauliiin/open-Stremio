package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.CachePolicy
import com.mdblisthub.tv.core.model.MediaType
import kotlinx.serialization.json.Json
import com.mdblisthub.tv.core.network.dto.MdbRatingDto
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class RatingCacheTest {
    @Test
    fun ratingTtlAtReleaseBoundaries() {
        val today = 1_767_225_600_000L // 2026-01-01 UTC
        val dates = mapOf(
            "2025-12-02" to 1L, // 30 days
            "2025-12-01" to 3L, // 31
            "2025-10-03" to 3L, // 90
            "2025-10-02" to 7L, // 91
            "2025-01-01" to 7L, // 365
            "2024-12-31" to 30L, // 366
        )
        for ((date, days) in dates) {
            assertEquals(date, TimeUnit.DAYS.toMillis(days), CachePolicy.ratingMs(MediaType.MOVIE, date, null, today))
        }
        assertEquals(TimeUnit.DAYS.toMillis(3), CachePolicy.ratingMs(MediaType.SHOW, null, "Returning Series", today))
        assertEquals(TimeUnit.DAYS.toMillis(30), CachePolicy.ratingMs(MediaType.SHOW, null, "Canceled", today))
    }

    @Test
    fun lookupMatchesProviderIdsAndKeepsOnlyValidRatings() {
        val response = Json.parseToJsonElement(
            """{"provider_id":"tmdb","provider_rating":"imdb","ratings":[
                {"id":603,"rating":8.7},{"id":"550","rating":8.8},{"id":123,"rating":null},{"id":321,"rating":0}
            ]}""",
        )
        val results = parseMdbImdbRatings(response)
        assertEquals(setOf("603", "550"), results.keys)
        assertEquals(8.7, results["603"]?.value)
    }

    @Test
    fun batchLimitsForFreeAndPaid(): Unit = runBlocking {
        val sizes = CopyOnWriteArrayList<Int>()
        val batches = RatingBatches(this) { _, _, ids ->
            sizes.add(ids.size)
            ids.associateWith { MdbRatingDto("imdb", 7.0) }
        }
        val ids = (1..24).map(Int::toString)
        for (paid in listOf(false, true)) {
            sizes.clear()
            val results = ids.map { id -> async { batches.lookup("test", MediaType.MOVIE, id, paid) } }
                .awaitAll()
            assertEquals(24, results.count { it?.value == 7.0 })
            assertEquals(if (paid) listOf(24) else listOf(4, 10, 10), sizes.sorted())
        }
    }

    @Test
    fun explicitSupporterFlagWinsAndMissingTierIsUnknown() {
        assertEquals(true, ratingSupporter(true, "free"))
        assertEquals(false, ratingSupporter(false, "supporter"))
        assertEquals(true, ratingSupporter(null, "supporter"))
        assertEquals(null, ratingSupporter(null, null))
        assertEquals(null, ratingSupporter(null, "unrecognized"))
    }
}
