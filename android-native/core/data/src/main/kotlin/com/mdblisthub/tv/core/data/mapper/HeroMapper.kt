package com.mdblisthub.tv.core.data.mapper

import com.mdblisthub.tv.core.database.entity.MediaDetailEntity
import com.mdblisthub.tv.core.model.CardArtwork
import com.mdblisthub.tv.core.model.MediaDetail
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.TmdbImages
import com.mdblisthub.tv.core.network.dto.TmdbDetailDto
import kotlin.math.roundToInt

/** A card's artwork and hero copy, from TMDB's answer to the artwork lookup. */
internal fun buildCardArtwork(
    tmdbId: Int,
    tmdb: TmdbDetailDto,
    landscapeUrl: String?,
    fallbackBackdropUrl: String?,
) = CardArtwork(
    tmdbId = tmdbId,
    imdbId = tmdb.externalIds?.imdbId,
    releaseDate = tmdb.date,
    status = tmdb.status,
    tmdbScore = (tmdb.voteAverage * 10).roundToInt().takeIf { it > 0 },
    landscapeUrl = landscapeUrl,
    backdropUrl = TmdbImages.url(tmdb.backdropPath, TmdbImages.BACKDROP_FANART) ?: fallbackBackdropUrl,
    title = localizedTitle(tmdb).takeIf { it.isNotBlank() },
    posterUrl = TmdbImages.url(localizedPosterPath(tmdb), TmdbImages.POSTER_CARD),
    logoUrl = TmdbImages.url(localizedLogoPath(tmdb.images), TmdbImages.LOGO),
    overview = tmdb.overview?.takeIf { it.isNotBlank() },
    genres = tmdb.genres.map { it.name },
    runtimeMinutes = tmdb.minutes,
)

/** The same, for a title whose full detail is already in Room. */
internal fun MediaDetailEntity.toCardArtwork(fallbackBackdropUrl: String?) = CardArtwork(
    tmdbId = tmdbId,
    imdbId = imdbId,
    releaseDate = releaseDate,
    status = status,
    tmdbScore = ratings.firstOrNull { it.key == "tmdb" }?.score,
    landscapeUrl = landscapeUrl,
    backdropUrl = backdropUrl ?: fallbackBackdropUrl,
    title = title.takeIf { it.isNotBlank() },
    posterUrl = TmdbImages.upscale(posterUrl),
    logoUrl = logoUrl,
    overview = overview,
    genres = genres,
    runtimeMinutes = runtimeMinutes,
)

/**
 * What the hero draws, from the lightweight lookup alone. Null when that
 * lookup failed, which it reports by having no title.
 */
internal fun CardArtwork.toHeroDetail(item: MediaItem, tmdbId: Int): MediaDetail? {
    val title = title ?: return null
    return MediaDetail(
        tmdbId = tmdbId,
        type = item.type,
        title = title,
        overview = overview,
        backdropUrl = backdropUrl ?: item.backdropUrl,
        logoUrl = logoUrl,
        year = releaseDate?.take(4)?.toIntOrNull(),
        releaseDate = releaseDate,
        runtimeMinutes = runtimeMinutes,
        genres = genres,
    )
}

/**
 * The full detail cut down to those same fields, so that its arrival equals
 * the lightweight answer already on screen and the hero does not redraw —
 * nor does it for a rating or a review landing later.
 */
internal fun MediaDetailEntity.toHeroDetail(item: MediaItem) = MediaDetail(
    tmdbId = tmdbId,
    type = item.type,
    title = title,
    overview = overview,
    backdropUrl = backdropUrl ?: item.backdropUrl,
    logoUrl = logoUrl,
    year = year,
    releaseDate = releaseDate,
    runtimeMinutes = runtimeMinutes,
    genres = genres,
)
