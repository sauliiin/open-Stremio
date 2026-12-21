package com.mdblisthub.tv

import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mdblisthub.tv.core.data.repository.MediaRepository
import com.mdblisthub.tv.core.database.HubDatabase
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.network.ApiConfig
import com.mdblisthub.tv.core.network.MdbRatingRequest
import com.mdblisthub.tv.core.network.HttpClients
import com.mdblisthub.tv.core.network.dto.MdbInfoDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.system.measureTimeMillis

@RunWith(AndroidJUnit4::class)
class LinkedMdblistTest {
    @Test
    fun linkedAccountPlanAndBatchResponse(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HubApplication
        val graph = app.graph
        val key = graph.session.currentKey()
        assumeTrue("Requires an already linked MDBList account", key.isNotBlank())
        val dto = graph.network.mdblist.user(key, cacheControl = "no-store")
        Log.i("OmniBenchmark", "MDBList is_supporter = ${dto.isSupporter}, plan resolved = ${!dto.plan.isNullOrBlank()}")
        val ids = FILMS.take(if (dto.isSupporter == true) 11 else 10)
        val result = graph.network.mdblist.imdbRatings("movie", key, MdbRatingRequest(ids.map(Int::toString)))
        assertEquals(ids.size, result.jsonObject.getValue("ratings").jsonArray.size)
        Log.i("OmniBenchmark", "MDBList batch returned ${ids.size} public IDs")
    }

    @Test
    fun paidHomeRatingsMatchDetailsAndReuseCache(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HubApplication
        val graph = app.graph
        val key = graph.session.currentKey()
        assumeTrue("Requires an already linked MDBList account", key.isNotBlank())
        assumeTrue("Requires a supporter MDBList account", graph.network.mdblist.user(key, cacheControl = "no-store").isSupporter == true)
        assertTrue(graph.auth.restore())
        assertTrue(graph.session.currentUser()?.isSupporter == true)

        val database = Room.inMemoryDatabaseBuilder(app, HubDatabase::class.java).build()
        try {
            val network = graph.network
            val media = MediaRepository(
                network.tmdb, network.mdblist, network.omdb, network.fanartTv, network.trakt,
                graph.session, database, this, network.catalogTraffic,
            )
            // Start both paths with a ready database and without cached title ratings.
            database.mediaDao().imdbRating("movie:0")
            val films = FILMS.map { MediaItem(tmdbId = it, type = MediaType.MOVIE, title = "") }
            val legacyClient = network.metadataClient.newBuilder().cache(null).build()
            val previousConcurrency = Semaphore(3)
            val expected = mutableMapOf<Int, String>()
            val before = measureTimeMillis {
                coroutineScope {
                    films.map { item ->
                        async {
                            delay(450)
                            previousConcurrency.withPermit {
                                val url = ApiConfig.MDBLIST_BASE.toHttpUrl().newBuilder()
                                    .addPathSegments("tmdb/movie/${item.tmdbId}")
                                    .addQueryParameter("apikey", key)
                                    .addQueryParameter("append_to_response", "review")
                                    .build()
                                val dto = withContext(Dispatchers.IO) {
                                    legacyClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                                        check(response.isSuccessful) { "MDBList legacy lookup returned HTTP ${response.code}" }
                                        HttpClients.json.decodeFromString(MdbInfoDto.serializer(), checkNotNull(response.body).string())
                                    }
                                }
                                val value = dto.ratings.firstOrNull { it.source == "imdb" }?.value
                                item.tmdbId to checkNotNull(value)
                            }
                        }
                    }.awaitAll().forEach { (id, value) ->
                        expected[id] = String.format(java.util.Locale.forLanguageTag("pt-BR"), "%.1f", value)
                    }
                }
            }

            val mdbHost = ApiConfig.MDBLIST_BASE.toHttpUrl().host
            val previousRequests = network.catalogTraffic.requestsToday()[mdbHost] ?: 0
            val actual: Map<Int, String>
            val cold = measureTimeMillis {
                actual = readHome(media, films)
            }
            assertEquals(expected, actual)
            val requests = (network.catalogTraffic.requestsToday()[mdbHost] ?: 0) - previousRequests
            assertTrue("Expected network batches and fewer requests than titles", requests in 1 until films.size)
            val requestsBeforeWarm = network.catalogTraffic.requestsToday()[mdbHost]
            val warm = measureTimeMillis { assertEquals(actual, readHome(media, films)) }
            assertEquals(requestsBeforeWarm, network.catalogTraffic.requestsToday()[mdbHost])

            val compareDetails = listOf(603, 550, 155)
            for (id in compareDetails) {
                assertTrue(media.ensureCompleteDetail(MediaType.MOVIE, id).isSuccess)
                val detail = checkNotNull(media.observeDetail(MediaType.MOVIE, id).first())
                assertEquals(actual[id], detail.ratings.firstOrNull { it.key == "imdb" }?.display)
            }
            Log.i(
                "OmniBenchmark",
                "ratings sample=${films.size} missing=0 legacy_ms=$before cold_ms=$cold warm_ms=$warm " +
                    "mdb_batches=$requests matching_details=${compareDetails.size}",
            )
            listOf("Above the Below", "Best Pancakes in the County").map { title ->
                async {
                    val search = network.tmdb.search(
                        ApiConfig.TMDB_KEY, language = "en-US", query = title,
                        includeAdult = false, page = 1,
                    )
                    val match = search.results.firstOrNull { it.title.equals(title, ignoreCase = true) }
                    val imdb = match?.let {
                        val scoring = media.ensureCompleteDetail(MediaType.MOVIE, it.id)
                        if (scoring.isFailure) return@async "$title: detail request failed"
                        val detail = media.observeDetail(MediaType.MOVIE, it.id).first()
                        detail?.ratings?.firstOrNull { rating -> rating.key == "imdb" }?.display
                            ?: "absent"
                    } ?: "no exact title match"
                    "$title: IMDb $imdb"
                }
            }.awaitAll().forEach { Log.i("OmniBenchmark", it) }
        } finally {
            database.close()
        }
    }

    @Test
    fun compareRecentTitlesWithMissingBadge(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HubApplication
        val graph = app.graph
        val key = graph.session.currentKey()
        assumeTrue(key.isNotBlank())
        listOf("Above the Below", "Best Pancakes in the County").map { title ->
            async {
                val tmdb = graph.network.tmdb
                val result = tmdb.search(ApiConfig.TMDB_KEY, "en-US", title, false, 1).results
                    .first { it.title.equals(title, ignoreCase = true) }
                val info = graph.network.mdblist.info("movie", result.id, key, "review")
                val batch = graph.network.mdblist.imdbRatings("movie", key, MdbRatingRequest(listOf(result.id.toString())))
                val art = graph.media.resolveCardArtwork(
                    MediaItem(tmdbId = result.id, type = MediaType.MOVIE, title = title),
                )
                Log.i("OmniBenchmark", "$title id=${result.id} batch=$batch detail_imdb=" +
                    "${info.ratings.firstOrNull { it.source == "imdb" }?.value} " +
                    "mdb_imdb_id=${info.ids?.imdb != null} art_imdb_id=${art.imdbId != null}")
            }
        }.awaitAll()
    }

    private suspend fun readHome(
        media: MediaRepository,
        films: List<MediaItem>,
    ): Map<Int, String> = withTimeout(30_000) {
        films.map { item ->
            async { item.tmdbId to media.observeHomeRating(item, focused = true).filterNotNull().first() }
        }.awaitAll().toMap()
    }

    private companion object {
        // Public TMDB IDs. The probe uses read-only endpoints and never logs credentials.
        val FILMS = listOf(603, 550, 155, 680, 238, 278, 13, 27205, 157336, 24428, 120, 121,
            122, 597, 98, 424, 497, 129, 274, 106646, 475557, 496243, 8587, 76341)
    }
}
