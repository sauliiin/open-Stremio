package com.mdblisthub.tv.core.data

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import com.mdblisthub.tv.core.model.MediaType

/**
 * How long each kind of cached thing stays good.
 *
 * These are the numbers that decide whether the app opens instantly or waits
 * on the network, so they are stated in one place rather than sprinkled
 * through the repositories. The rule behind them: a row is refreshed on the
 * timescale its upstream actually changes, and a title's facts barely change
 * at all.
 */
object CachePolicy {

    /** mdblist rebuilds dynamic lists a few times a day. */
    val LISTS_MS: Long = TimeUnit.HOURS.toMillis(6)

    /** The contents of one list. Same reasoning, same window. */
    val LIST_ITEMS_MS: Long = TimeUnit.HOURS.toMillis(6)

    /** Cast, artwork and ratings. Ratings drift; nothing else does. */
    val DETAIL_MS: Long = TimeUnit.DAYS.toMillis(7)

    /**
     * A detail row built while mdblist or OMDb was failing — see
     * `MediaDetailEntity.metadataComplete`. Short, because the row is wrong
     * rather than merely old; long enough that a card the remote sweeps past
     * repeatedly does not retry a rate-limited API on every focus.
     */
    val PARTIAL_DETAIL_MS: Long = TimeUnit.MINUTES.toMillis(10)

    val REVIEWS_MS = TimeUnit.DAYS.toMillis(7)
    val RECOMMENDATIONS_MS = TimeUnit.HOURS.toMillis(12)
    val RATING_MISS_MS = TimeUnit.DAYS.toMillis(1)
    val ARCHIVE_MS = TimeUnit.DAYS.toMillis(90)

    fun isEnded(status: String?) = status.equals("Ended", true) ||
        status.equals("Canceled", true) || status.equals("Cancelled", true)

    fun episodesMs(status: String?) = if (isEnded(status)) ARCHIVE_MS
        else TimeUnit.HOURS.toMillis(12)

    fun detailsMs(type: MediaType, release: String?, status: String?): Long = when {
        type == MediaType.SHOW && isEnded(status) -> ARCHIVE_MS
        type == MediaType.MOVIE && daysSinceRelease(release, System.currentTimeMillis()) > 365 -> ARCHIVE_MS
        else -> DETAIL_MS
    }

    fun ratingMs(type: MediaType, release: String?, status: String?, now: Long): Long {
        val days = if (type == MediaType.SHOW) {
            if (isEnded(status)) 30L else 3L
        } else when (daysSinceRelease(release, now)) {
            in Long.MIN_VALUE..30 -> 1L
            in 31..90 -> 3L
            in 91..365 -> 7L
            else -> 30L
        }
        return TimeUnit.DAYS.toMillis(days)
    }

    private fun daysSinceRelease(release: String?, now: Long): Long {
        if (release.isNullOrBlank()) return 0
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val millis = runCatching { date.parse(release)?.time }.getOrNull() ?: return 0
        return TimeUnit.MILLISECONDS.toDays(now - millis)
    }

    /** Watchlist membership, which the user changes from other devices. */
    val LIBRARY_MS: Long = TimeUnit.MINUTES.toMillis(30)

    /** Detail rows for titles no longer in any list are dropped after this. */
    val ORPHAN_DETAIL_MS: Long = TimeUnit.DAYS.toMillis(30)

    fun isStale(fetchedAt: Long?, maxAge: Long, now: Long = System.currentTimeMillis()): Boolean =
        fetchedAt == null || fetchedAt <= 0L || now - fetchedAt > maxAge
}
