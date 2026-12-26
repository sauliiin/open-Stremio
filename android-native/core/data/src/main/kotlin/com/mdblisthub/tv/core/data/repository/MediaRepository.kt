package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.CachePolicy
import com.mdblisthub.tv.core.data.SessionStore
import com.mdblisthub.tv.core.data.mapper.buildCardArtwork
import com.mdblisthub.tv.core.data.mapper.buildDetailEntity
import com.mdblisthub.tv.core.data.mapper.localizedFanartUrl
import com.mdblisthub.tv.core.data.mapper.localizedTmdbLandscapeUrl
import com.mdblisthub.tv.core.data.mapper.toCardArtwork
import com.mdblisthub.tv.core.data.mapper.toDomain
import com.mdblisthub.tv.core.data.mapper.toEntity
import com.mdblisthub.tv.core.data.mapper.toHeroDetail
import com.mdblisthub.tv.core.database.HubDatabase
import com.mdblisthub.tv.core.model.AppError
import com.mdblisthub.tv.core.model.Episode
import com.mdblisthub.tv.core.model.CardArtwork
import com.mdblisthub.tv.core.model.MediaDetail
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.orFail
import com.mdblisthub.tv.core.model.requireOrFail
import com.mdblisthub.tv.core.network.ApiConfig
import com.mdblisthub.tv.core.network.FanartTvApi
import com.mdblisthub.tv.core.network.MdblistApi
import com.mdblisthub.tv.core.network.OmdbApi
import com.mdblisthub.tv.core.network.TmdbApi
import com.mdblisthub.tv.core.network.TraktApi
import com.mdblisthub.tv.core.network.dto.MdbInfoDto
import com.mdblisthub.tv.core.network.dto.OmdbDto
import androidx.room.withTransaction
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import com.mdblisthub.tv.core.data.mapper.tmdbReviews
import com.mdblisthub.tv.core.data.mapper.traktReviews
import com.mdblisthub.tv.core.data.mapper.RatingsMapper
import com.mdblisthub.tv.core.network.CatalogTraffic
import com.mdblisthub.tv.core.network.MdbRatingRequest
import com.mdblisthub.tv.core.database.entity.MediaDetailEntity
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * One title, assembled from several APIs and kept in Room.
 *
 * `observeDetail` never touches the network — it emits the cached row, or null
 * when there is none. `ensureDetail` is what fills it, and the workers call
 * the same path ahead of time so that by the time someone opens a title the
 * answer is usually already sitting in the database.
 */
class MediaRepository(
    private val tmdbApi: TmdbApi,
    private val mdblistApi: MdblistApi,
    private val omdbApi: OmdbApi,
    private val fanartTvApi: FanartTvApi,
    private val traktApi: TraktApi,
    private val session: SessionStore,
    private val database: HubDatabase,
    private val scope: CoroutineScope,
    private val traffic: CatalogTraffic,
) {
    private val mediaDao = database.mediaDao()
    private val ratingBatches = RatingBatches(scope) { key, type, ids ->
        parseMdbImdbRatings(mdblistApi.imdbRatings(type.mdblist, key, MdbRatingRequest(ids)))
    }
    private val homeRatings = HomeRatings(mediaDao, session, traffic, ratingBatches, ::loadMdbInfo, ::loadOmdb)
    private val omdbPermits = Semaphore(6)
    private val detailLocks = Array(128) { Mutex() }
    private val detailFailures = android.util.LruCache<String, Long>(512)
    private val artworkCache = android.util.LruCache<String, CardArtwork>(512)
    private val artworkLocks = Array(128) { Mutex() }
    private val _localeGeneration = MutableStateFlow(0)

    private class ArtworkWrite(val tmdbId: Int, val type: String, val artwork: CardArtwork, val locale: Int)

    /**
     * Card art on its way to Room, written in batches.
     *
     * Every write to `media` makes every list on screen query and compose
     * again. One write per card meant doing that dozens of times while a row
     * was filling in, for a value the card already has in memory — Room only
     * wants it for the next launch.
     */
    private val artworkWrites = ConcurrentLinkedQueue<ArtworkWrite>()
    private val artworkWriteScheduled = AtomicBoolean(false)

    private fun saveArtworkSoon(write: ArtworkWrite) {
        artworkWrites += write
        if (!artworkWriteScheduled.compareAndSet(false, true)) return
        scope.launch {
            delay(ARTWORK_WRITE_DELAY_MS)
            artworkWriteScheduled.set(false)
            // Art chosen for a language since switched away from stays out.
            val batch = generateSequence { artworkWrites.poll() }
                .filter { it.locale == _localeGeneration.value }
                .toList()
            runCatching {
                database.withTransaction {
                    batch.forEach {
                        mediaDao.updateArtwork(it.tmdbId, it.type, it.artwork.landscapeUrl, it.artwork.backdropUrl)
                        mediaDao.updateDetailArtwork(it.tmdbId, it.type, it.artwork.landscapeUrl, it.artwork.backdropUrl)
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    private val imdbToTmdb = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun observeHomeRating(item: MediaItem, focused: Boolean): Flow<String?> = homeRatings.observe(item, focused)

    suspend fun refreshSpotlightRating(item: MediaItem) =
        homeRatings.refreshVisible(item, openingDetail = false)

    fun observeDetail(type: MediaType, tmdbId: Int): Flow<MediaDetail?> =
        combine(
            mediaDao.observeDetail(tmdbId, type.mdblist),
            mediaDao.observeImdbRating("${type.mdblist}:$tmdbId"),
        ) { detail, rating ->
            detail?.toDomain()?.let {
                if (rating == null) it else it.copy(
                    ratings = RatingsMapper.merge(rating.ratings, it.ratings.filter { badge -> badge.key != "imdb" }),
                )
            }
        }.distinctUntilChanged()

    /**
     * The card row, straight from Room and without ever touching the network.
     *
     * This exists so playback does not have to wait on [ensureDetail]. The
     * addons are indexed by IMDb id and the decoy check needs a runtime —
     * both of which the list sync already wrote here, for free, while the
     * detail row costs three API calls. Null simply means the title arrived by
     * some path that never cached a card, and the caller falls back to detail.
     */
    suspend fun cachedCard(type: MediaType, tmdbId: Int): MediaItem? =
        mediaDao.card(tmdbId, type.mdblist)?.toDomain()

    /** The cached detail row without subscribing, for the same reason. */
    suspend fun cachedDetail(type: MediaType, tmdbId: Int): MediaDetail? =
        mediaDao.detail(tmdbId, type.mdblist)?.toDomain()

    /**
     * Resolves only what a visible card needs: its title, poster and
     * landscape art in the interface language, English as the fallback.
     *
     * This deliberately avoids MDBList, OMDb, cast, reviews and the rest of
     * full detail hydration. Every composed card can call it immediately
     * without focus turning a row of artwork into a serial metadata crawl.
     * A detail row already chosen under the current language rules answers
     * from Room with no request at all.
     */
    suspend fun resolveCardArtwork(item: MediaItem): CardArtwork {
        val key = "${ApiConfig.LANGUAGE}:${item.key}"
        artworkCache.get(key)?.let { return it }
        // Off the caller's thread: cards ask from the main one, and sorting
        // through a title's artwork there cost frames while a row scrolled.
        return withContext(Dispatchers.Default) { lookUpCardArtwork(key, item) }
    }

    private suspend fun lookUpCardArtwork(key: String, item: MediaItem): CardArtwork =
        artworkLocks[key.hashCode().and(Int.MAX_VALUE) % artworkLocks.size].withLock {
            artworkCache.get(key) ?: loadCardArtwork(item).also { artwork ->
                if (artwork.title != null || artwork.posterUrl != null) artworkCache.put(key, artwork)
            }
        }

    /**
     * What Home's hero draws for a title, and nothing else.
     *
     * Answered from the lookup the title's own card already made, so a hero
     * never waits for full hydration. The full detail takes over once it is
     * in Room; its hero fields normally match, and then nothing is emitted.
     */
    fun observeHero(item: MediaItem): Flow<MediaDetail?> = flow {
        val artwork = resolveCardArtwork(item)
        val tmdbId = artwork.tmdbId ?: item.tmdbId
        if (tmdbId <= 0) {
            emit(null)
            return@flow
        }
        val preview = artwork.toHeroDetail(item, tmdbId)
        emitAll(
            mediaDao.observeDetail(tmdbId, item.type.mdblist)
                .map { full -> full?.toHeroDetail(item) ?: preview },
        )
    }.distinctUntilChanged()

    private suspend fun loadCardArtwork(item: MediaItem): CardArtwork {
        val resolvedTmdbId = item.tmdbId.takeIf { it > 0 }
            ?: item.imdbId?.let { resolveImdb(item.type, it).getOrNull() }
            ?: return CardArtwork(landscapeUrl = item.landscapeUrl, backdropUrl = item.backdropUrl)

        val cached = mediaDao.detail(resolvedTmdbId, item.type.mdblist)
        if (cached != null && cached.fetchedAt >= LOCALIZED_ARTWORK_V1_MS) {
            return cached.toCardArtwork(item.backdropUrl)
        }

        val locale = _localeGeneration.value
        return runCatching {
            val tmdb = tmdbApi.detail(
                type = item.type.tmdb,
                tmdbId = resolvedTmdbId,
                apiKey = ApiConfig.TMDB_KEY,
                language = ApiConfig.LANGUAGE,
                append = ARTWORK_APPEND,
                imageLanguage = TmdbApi.imageLanguages(),
                videoLanguage = TmdbApi.VIDEO_LANGUAGES,
            )
            val tmdbLandscape = localizedTmdbLandscapeUrl(tmdb.images)
            val fanartId = if (item.type == MediaType.SHOW) tmdb.externalIds?.tvdbId else resolvedTmdbId
            val fanartLandscape = if (tmdbLandscape == null) {
                fanartId?.takeIf { it > 0 }?.let { getFanartLandscapeUrl(item.type, it) }
            } else {
                null
            }
            val artwork = buildCardArtwork(
                tmdbId = resolvedTmdbId,
                tmdb = tmdb,
                landscapeUrl = tmdbLandscape ?: fanartLandscape,
                fallbackBackdropUrl = cached?.backdropUrl ?: item.backdropUrl,
            )
            saveArtworkSoon(ArtworkWrite(resolvedTmdbId, item.type.mdblist, artwork, locale))
            artwork
        }.getOrElse {
            if (it is CancellationException) throw it
            CardArtwork(
                tmdbId = resolvedTmdbId,
                imdbId = cached?.imdbId,
                landscapeUrl = cached?.landscapeUrl ?: item.landscapeUrl,
                backdropUrl = cached?.backdropUrl ?: item.backdropUrl,
            )
        }
    }

    /**
     * Drops everything cached in the previous interface language — titles,
     * synopses, posters, logos and card art — so the next screen asks TMDB
     * again in the new one.
     */
    suspend fun forgetLocalizedMetadata() {
        database.withTransaction {
            mediaDao.clearDetails()
            mediaDao.clearEpisodes()
            mediaDao.clearLandscapeArtwork()
        }
        artworkCache.evictAll()
        _localeGeneration.update { it + 1 }
    }

    /**
     * Bumped after [forgetLocalizedMetadata], so in-memory card caches built
     * in the previous language know to start over.
     */
    val localeGeneration: StateFlow<Int> = _localeGeneration.asStateFlow()

    fun observeEpisodes(showTmdbId: Int, seasonNumber: Int): Flow<List<Episode>> =
        mediaDao.observeEpisodes(showTmdbId, seasonNumber).map { rows -> rows.map { it.toDomain() } }

    suspend fun getFanartBackdropUrl(type: MediaType, tmdbId: Int): String? = runCatching {
        val mediaTypeStr = if (type == MediaType.SHOW) "tv" else "movies"
        val response = fanartTvApi.getArt(mediaTypeStr, tmdbId)
        val backgrounds = if (type == MediaType.SHOW) {
            response.showbackground
        } else {
            response.moviebackground
        }
        
        backgrounds
            ?.filter { it.url?.startsWith("http") == true }
            ?.maxByOrNull { it.likes?.toIntOrNull() ?: 0 }
            ?.url
    }.getOrNull()

    /**
     * Artwork for a 16:9 shelf card. Fanart's `thumb` collections are authored
     * for this exact shape. Generic Fanart backgrounds are deliberately not
     * accepted here — they are backdrops, not card art.
     */
    private suspend fun getFanartLandscapeUrl(type: MediaType, fanartId: Int): String? = runCatching {
        val mediaTypeStr = if (type == MediaType.SHOW) "tv" else "movies"
        val response = fanartTvApi.getArt(mediaTypeStr, fanartId)
        val thumbs = if (type == MediaType.SHOW) response.tvthumb else response.moviethumb
        localizedFanartUrl(thumbs)
    }.getOrNull()

    /** Resolves Stremio catalog cards, which are commonly identified only by IMDb ID. */
    suspend fun resolveImdb(type: MediaType, imdbId: String): Result<Int> = runCatching {
        requireOrFail(imdbId.startsWith("tt", ignoreCase = true)) { AppError.InvalidImdbId }
        val cacheKey = "${type.mdblist}:$imdbId"
        imdbToTmdb[cacheKey]
            ?: mediaDao.tmdbIdForImdb(imdbId, type.mdblist)
            ?: tmdbApi.findByImdb(
                imdbId = imdbId,
                apiKey = ApiConfig.TMDB_KEY,
                language = ApiConfig.LANGUAGE,
            ).let { result ->
                val id = if (type == MediaType.SHOW) {
                    result.tvResults.firstOrNull()?.id
                } else {
                    result.movieResults.firstOrNull()?.id
                }
                (id?.takeIf { it > 0 }).orFail { AppError.TmdbTitleNotFound }
            }.also { imdbToTmdb[cacheKey] = it }
    }

    /**
     * Background warming — the prefetcher on card focus, and the worker in
     * bulk. A degraded row is retried, but only after
     * [CachePolicy.PARTIAL_DETAIL_MS], so sweeping the remote across a row of
     * rate-limited titles does not turn every focus into another failed call.
     */
    suspend fun ensureDetail(type: MediaType, tmdbId: Int, force: Boolean = false): Result<Unit> =
        ensure(type, tmdbId, force, openingDetail = false)

    suspend fun ensureCompleteDetail(type: MediaType, tmdbId: Int): Result<Unit> =
        ensure(type, tmdbId, force = false, openingDetail = true)

    private suspend fun ensure(
        type: MediaType,
        tmdbId: Int,
        force: Boolean,
        openingDetail: Boolean,
    ): Result<Unit> = runCatching {
        val key = "${type.mdblist}:$tmdbId"
        val apiKey = session.currentKey()
        val quota = traffic.quotaFraction(apiKey)
        if (!openingDetail && !force && quota != null && quota < 0.5) return@runCatching

        detailLocks[key.hashCode().and(Int.MAX_VALUE) % detailLocks.size].withLock {
            if (!force && !CachePolicy.isStale(detailFailures.get(key), CachePolicy.PARTIAL_DETAIL_MS)) {
                return@withLock
            }
            val saved = mediaDao.detail(tmdbId, type.mdblist)
            val ttl = if (saved?.metadataComplete == false) CachePolicy.PARTIAL_DETAIL_MS
                else CachePolicy.detailsMs(type, saved?.releaseDate, saved?.status)
            try {
                if (force || saved == null || saved.fetchedAt < LOCALIZED_ARTWORK_V1_MS ||
                    CachePolicy.isStale(saved.fetchedAt, ttl)
                ) {
                    hydrate(type, tmdbId, saved, allowMdb = quota != 0.0)
                } else if (openingDetail) {
                    coroutineScope {
                        val rating = async { homeRatings.refreshVisible(saved.ratingItem(type), openingDetail = true) }
                        val reviewsAt = saved.reviewsFetchedAt.takeIf { it > 0 } ?: saved.fetchedAt
                        if (CachePolicy.isStale(reviewsAt, CachePolicy.REVIEWS_MS)) {
                            refreshReviews(type, saved, allowMdb = quota != 0.0)
                        }
                        rating.await()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                detailFailures.put(key, System.currentTimeMillis())
                throw e
            }
        }
    }

    private fun MediaDetailEntity.ratingItem(type: MediaType) = MediaItem(
        tmdbId = tmdbId, type = type, title = title, imdbId = imdbId,
        releaseDate = releaseDate, status = status,
    )

    private suspend fun loadTraktComments(type: MediaType, imdbId: String?) =
        if (imdbId.isNullOrBlank() || ApiConfig.TRAKT_CLIENT_ID.isBlank()) null else
            traktApi.comments(if (type == MediaType.SHOW) "shows" else "movies", imdbId, limit = TRAKT_COMMENTS_LIMIT)

    private suspend fun refreshReviews(type: MediaType, saved: MediaDetailEntity, allowMdb: Boolean) =
        coroutineScope {
            val tmdb = async { tmdbApi.reviews(type.tmdb, saved.tmdbId, ApiConfig.TMDB_KEY, ApiConfig.LANGUAGE) }
            val direct = async {
                runCatching { loadTraktComments(type, saved.imdbId) }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
            }
            val local = tmdbReviews(tmdb.await())
            val trakt = traktReviews(direct.await(), null).ifEmpty {
                if (allowMdb) traktReviews(null, loadMdbInfo(type, saved.tmdbId)) else emptyList()
            }
            val previous = saved.reviews.filter { it.provider == com.mdblisthub.tv.core.model.ReviewProvider.TRAKT }
            mediaDao.updateReviews(
                saved.tmdbId, saved.type, local + trakt.ifEmpty { previous }, System.currentTimeMillis(),
            )
        }

    // Identical request URLs let posters and details share OkHttp's metadata cache.
    private suspend fun loadMdbInfo(type: MediaType, tmdbId: Int): MdbInfoDto? {
        val apiKey = session.currentKey()
        if (apiKey.isBlank() || tmdbId <= 0) return null
        // MDBList only includes reviews with the singular "review" parameter.
        return mdblistApi.info(type.mdblist, tmdbId, apiKey, "review")
    }

    private suspend fun loadOmdb(imdbId: String?): OmdbDto? {
        if (imdbId.isNullOrBlank() || ApiConfig.OMDB_KEY.isBlank()) return null
        return omdbPermits.withPermit { omdbApi.byImdb(ApiConfig.OMDB_KEY, imdbId, "full") }.also { dto ->
            val error = dto.error
            if (!dto.ok && !error.isNullOrBlank() && !error.contains("not found", ignoreCase = true)) {
                throw java.io.IOException("OMDb rejected the lookup")
            }
        }
    }

    /**
     * The expensive path, and the one the metadata worker runs in bulk.
     *
     * TMDB goes first because it resolves the IMDb id OMDb is keyed by;
     * mdblist and OMDb then run together. Both are allowed to fail — a title
     * with no aggregated ratings still has a detail screen worth showing —
     * but the row records that they did, so the failure is retried instead of
     * being cached as the truth for a week.
     */
    private suspend fun hydrate(type: MediaType, tmdbId: Int, saved: MediaDetailEntity?, allowMdb: Boolean) = coroutineScope {
        val tmdb = tmdbApi.detail(
            type = type.tmdb,
            tmdbId = tmdbId,
            apiKey = ApiConfig.TMDB_KEY,
            language = ApiConfig.LANGUAGE,
            append = TmdbApi.DETAIL_APPEND,
            imageLanguage = TmdbApi.imageLanguages(),
            videoLanguage = TmdbApi.VIDEO_LANGUAGES,
        )

        val imdbId = tmdb.externalIds?.imdbId

        // `Result`, not `getOrNull()`: "the call failed" and "the call
        // answered with nothing" produce the same null but mean opposite
        // things to the cache — one is worth retrying, the other is the
        // title's actual truth.
        val fetchedAt = System.currentTimeMillis()
        val info = async { runCatching { if (allowMdb) loadMdbInfo(type, tmdbId) else null } }
        val omdb = async {
            runCatching { loadOmdb(imdbId ?: info.await().getOrNull()?.ids?.imdb) }
        }
        val traktComments = async {
            runCatching { loadTraktComments(type, imdbId) }
                .onFailure { if (it is CancellationException) throw it }.getOrNull()
        }
        // Fanart.tv keys films by TMDB id, but series by TVDB id.
        val fanartId = if (type == MediaType.SHOW) tmdb.externalIds?.tvdbId else tmdbId
        val fanartLandscape = async {
            fanartId?.takeIf { it > 0 }?.let { getFanartLandscapeUrl(type, it) }
        }

        val infoResult = info.await()
        val omdbResult = omdb.await()
        infoResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        omdbResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val failed = infoResult.isFailure || omdbResult.isFailure || !allowMdb

        // A language-tagged TMDB backdrop generally carries the movie's title
        // or campaign treatment and works as card art. Untagged imagery is a
        // plain backdrop and therefore belongs only to the final fallback.
        val tmdbLandscape = localizedTmdbLandscapeUrl(tmdb.images)

        val entity = buildDetailEntity(
            type = type,
            tmdbId = tmdbId,
            tmdb = tmdb,
            info = infoResult.getOrNull(),
            omdb = omdbResult.getOrNull(),
            now = fetchedAt,
            metadataComplete = !failed,
            traktComments = traktComments.await(),
        ).let { detail ->
            // Explicit order requested by Primefly: TMDB landscape collection,
            // Fanart.tv landscape, then the title's generic backdrop field.
            val shared = mediaDao.imdbRating("${type.mdblist}:$tmdbId")
            val merged = RatingsMapper.merge(
                detail.ratings, shared?.ratings.orEmpty(),
                saved?.ratings.orEmpty().filter { failed || it.key != "imdb" },
            )
            detail.copy(
                landscapeUrl = tmdbLandscape ?: fanartLandscape.await() ?: saved?.landscapeUrl,
                ratings = merged,
                reviews = detail.reviews.ifEmpty { saved?.reviews.orEmpty() },
                reviewsFetchedAt = fetchedAt,
            )
        }
        if (allowMdb || entity.ratings.imdbBadge() != null) {
            homeRatings.recordDetail(entity.ratingItem(type), entity.ratings, fetchedAt, failed)
        }
        mediaDao.upsertDetail(entity)
    }

    suspend fun ensureEpisodes(
        showTmdbId: Int,
        seasonNumber: Int,
        force: Boolean = false,
    ): Result<Unit> = runCatching {
        val fetchedAt = mediaDao.episodesFetchedAt(showTmdbId, seasonNumber)
        val status = mediaDao.detail(showTmdbId, MediaType.SHOW.mdblist)?.status
        if (!force && !CachePolicy.isStale(fetchedAt, CachePolicy.episodesMs(status))) return@runCatching

        val now = System.currentTimeMillis()
        val season = tmdbApi.season(showTmdbId, seasonNumber, ApiConfig.TMDB_KEY, ApiConfig.LANGUAGE)
        mediaDao.upsertEpisodes(season.episodes.map { it.toEntity(showTmdbId, now) })
    }
}

/** Longer than a row takes to fill, so one write covers it. */
private const val ARTWORK_WRITE_DELAY_MS = 3_000L

/** Forces pre-fix cached details to choose card artwork again exactly once. */
/**
 * Re-chooses logo, poster, title and card art once under the interface-
 * language-then-English rule; older rows were picked with Portuguese and
 * English hard-coded, whatever the interface said.
 */
private const val LOCALIZED_ARTWORK_V1_MS = 1_794_528_000_000L
/**
 * Comments fetched per title, before spoilers and one-liners are dropped.
 * Trakt pages default to ten, which would often leave nothing after filtering.
 */
private const val TRAKT_COMMENTS_LIMIT = 40
/** `translations` carries the English title fallback; see `localizedTitle`. */
private const val ARTWORK_APPEND = "external_ids,images,translations"
