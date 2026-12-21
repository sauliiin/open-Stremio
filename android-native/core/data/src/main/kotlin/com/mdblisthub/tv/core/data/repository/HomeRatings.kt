package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.CachePolicy
import com.mdblisthub.tv.core.data.SessionStore
import com.mdblisthub.tv.core.data.mapper.RatingsMapper
import com.mdblisthub.tv.core.database.dao.CardRatings
import com.mdblisthub.tv.core.database.dao.MediaDao
import com.mdblisthub.tv.core.database.entity.ImdbRatingEntity
import com.mdblisthub.tv.core.model.HubUser
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.RatingBadge
import com.mdblisthub.tv.core.network.CatalogTraffic
import com.mdblisthub.tv.core.network.dto.MdbInfoDto
import com.mdblisthub.tv.core.network.dto.OmdbDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import retrofit2.HttpException

internal class HomeRatings(
    private val dao: MediaDao,
    private val session: SessionStore,
    private val traffic: CatalogTraffic,
    private val batches: RatingBatches,
    private val loadMdbInfo: suspend (MediaType, Int) -> MdbInfoDto?,
    private val loadOmdb: suspend (String?) -> OmdbDto?,
) {
    private val legacySlots = Semaphore(4)
    private val locks = Array(256) { Mutex() }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(item: MediaItem, focused: Boolean): Flow<String?> =
        session.user.distinctUntilChanged().flatMapLatest { user ->
            val paid = user.isRatingSupporter()
            val details = if (item.tmdbId > 0) dao.observeCardRatings(item.tmdbId, item.type.mdblist)
                else flowOf(null)
            val stored = dao.observeImdbRating(item.key).distinctUntilChanged()
            val values = combine(details.distinctUntilChanged(), stored) { detail, rating ->
                val imdb = if (rating != null) rating.ratings.imdbBadge() else detail?.ratings?.imdbBadge()
                imdb?.display ?: if (!paid) fallback(item) else null
            }.distinctUntilChanged()

            channelFlow {
                launch { refresh(item, paid, focused, details.first()) }
                values.collect { send(it) }
            }
        }.distinctUntilChanged()

    suspend fun refreshVisible(item: MediaItem, openingDetail: Boolean) {
        val user = session.currentUser()
        val detail = dao.observeCardRatings(item.tmdbId, item.type.mdblist).first()
        refresh(item, user.isRatingSupporter(), focused = true, detail = detail, openingDetail = openingDetail)
    }

    private suspend fun refresh(
        item: MediaItem,
        paid: Boolean,
        focused: Boolean,
        detail: CardRatings?,
        openingDetail: Boolean = false,
    ) {
        if (item.tmdbId <= 0 && item.imdbId.isNullOrBlank()) return
        if (!paid && !focused && item.score != null) return

        val key = session.currentKey()
        val quota = traffic.quotaFraction(key)
        val useMdb = item.tmdbId > 0 && key.isNotBlank() &&
            (quota == null || quota > 0 && (openingDetail || (focused && quota >= 0.10) ||
                (!focused && quota >= if (paid) 0.25 else 0.50)))

        if (!useMdb && !focused && !openingDetail) return
        val lock = locks[item.key.hashCode().and(Int.MAX_VALUE) % locks.size]
        lock.withLock {
            val cached = dao.imdbRating(item.key)
            val now = System.currentTimeMillis()
            val release = item.releaseDate ?: detail?.releaseDate ?: cached?.releaseDate
            val status = item.status ?: detail?.status ?: cached?.status
            val ttl = CachePolicy.ratingMs(item.type, release, status, now)
            if (cached != null) {
                val maxAge = when {
                    cached.failed -> CachePolicy.PARTIAL_DETAIL_MS
                    cached.ratings.isEmpty() -> CachePolicy.RATING_MISS_MS
                    else -> ttl
                }
                if (!CachePolicy.isStale(cached.attemptedAt, maxAge, now) &&
                    !(focused && !cached.failed && cached.ratings.isEmpty() && cached.imdbId == null &&
                        item.imdbId != null)
                ) return@withLock
            } else if (detail?.ratings?.imdbBadge() != null &&
                !CachePolicy.isStale(detail.fetchedAt, ttl, now)
            ) return@withLock

            var info: MdbInfoDto? = null
            var failed = !useMdb && key.isNotBlank() && item.tmdbId > 0
            var checkedOmdb = false
            val rating = try {
                if (useMdb) {
                    try {
                        RatingsMapper.fromMdblist(
                            listOfNotNull(batches.lookup(key, item.type, item.tmdbId.toString(), paid)),
                        ).imdbBadge()
                    } catch (e: HttpException) {
                        // Older server versions can lack the batch route.
                        if (e.code() !in listOf(404, 405, 501)) throw e
                        info = legacySlots.withPermit { loadMdbInfo(item.type, item.tmdbId) }
                        RatingsMapper.fromMdblist(info?.ratings).imdbBadge()
                    }
                } else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                null
            }
            val imdbId = item.imdbId ?: detail?.imdbId ?: info?.ids?.imdb ?: cached?.imdbId
            val imdb = rating ?: if ((paid || focused) && imdbId != null) {
                try {
                    checkedOmdb = true
                    RatingsMapper.fromOmdb(loadOmdb(imdbId)).imdbBadge()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                    null
                }
            } else null

            // A later focus may complete a lookup that had no IMDb ID or OMDb budget.
            if (imdb == null && !failed && !checkedOmdb && !useMdb) return@withLock
            val previous = cached?.ratings?.imdbBadge() ?: detail?.ratings?.imdbBadge()
            dao.upsertImdbRating(
                ImdbRatingEntity(
                    item.key, listOfNotNull(imdb ?: previous?.takeIf { failed }), now, failed,
                    release ?: info?.released, status, imdbId.takeIf { checkedOmdb || imdb != null },
                ),
            )
        }
    }

    suspend fun recordDetail(
        item: MediaItem,
        ratings: List<RatingBadge>,
        fetchedAt: Long,
        failed: Boolean,
    ) {
        locks[item.key.hashCode().and(Int.MAX_VALUE) % locks.size].withLock {
            val old = dao.imdbRating(item.key)
            if (old != null && old.attemptedAt >= fetchedAt) return
            dao.upsertImdbRating(
                ImdbRatingEntity(
                    item.key,
                    listOfNotNull(ratings.imdbBadge() ?: old?.ratings?.imdbBadge()?.takeIf { failed }),
                    fetchedAt,
                    failed,
                    item.releaseDate,
                    item.status,
                    item.imdbId,
                ),
            )
        }
    }

    private fun fallback(item: MediaItem): String? =
        (item.score ?: item.tmdbScore)?.takeIf { it in 1..100 }?.let {
            String.format(Locale.forLanguageTag("pt-BR"), "%.1f", it / 10.0)
        }
}

internal fun HubUser?.isRatingSupporter(): Boolean = ratingSupporter(isSupporter = this?.isSupporter, plan = this?.plan) == true

internal fun ratingSupporter(isSupporter: Boolean?, plan: String?): Boolean? =
    isSupporter ?: when (plan?.trim()?.lowercase(Locale.ROOT)) {
        "supporter", "patron", "premium", "paid", "pro" -> true
        "free", "regular", "basic" -> false
        else -> null
    }


internal suspend fun fetchHomeImdb(
    item: MediaItem,
    loadMdbInfo: suspend (MediaType, Int) -> MdbInfoDto?,
    loadOmdb: suspend (String?) -> OmdbDto?,
): String? {
    val info = optional { loadMdbInfo(item.type, item.tmdbId) }
    RatingsMapper.fromMdblist(info?.ratings).imdbBadge()?.let { return it.display }
    val imdbId = item.imdbId ?: info?.ids?.imdb
    return RatingsMapper.fromOmdb(optional { loadOmdb(imdbId) }).imdbBadge()?.display
}

internal fun List<RatingBadge>.imdbBadge(): RatingBadge? =
    firstOrNull { it.key == "imdb" && (it.score ?: 0) > 0 }

private suspend fun <T> optional(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
