package com.mdblisthub.tv.ui.home

import android.content.Context
import coil3.ColorImage
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import com.mdblisthub.tv.HubApplication
import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.ui.component.CardWarmup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Has Home's cards and heroes ready before focus reaches them.
 *
 * It asks only for the lightweight lookup every card makes anyway (see
 * `MediaRepository.resolveCardArtwork`), never for the full detail: that one
 * costs several services per title and belongs to the focused card alone.
 *
 * Images are fetched for every visible card but *decoded* only for the few
 * the next press can land on. One backdrop is about 3.6 MB of bitmap, and a
 * screenful of them would push the posters out of the memory cache.
 *
 * Nothing new starts while focus is moving. Fetching and decoding compete with
 * the scroll for the same few cores, and a card swept past needs neither.
 *
 * Nor does anything start for later while a poster on screen is still
 * downloading. The two shared the network at first, and on a cold cache that
 * held whole rows of posters back for seconds.
 *
 * [showsHero] is false while nothing on screen follows focus, in which case
 * only the posters of the rows ahead are worth fetching.
 */
internal class HomeWarmup(
    private val context: Context,
    private val graph: DataGraph,
    private val scope: CoroutineScope,
    private val showsHero: () -> Boolean,
    private val landscapeCards: () -> Boolean,
) : CardWarmup {
    private val budget = (context.applicationContext as HubApplication).artworkBudget
    private var settling: Job? = null

    /** Whatever the UI itself is downloading; [backgroundFetcher] has its own. */
    private val onScreen = graph.network.imageClient.dispatcher
    private val queue: WarmupQueue = WarmupQueue(scope, QUEUE_CAPACITY) { priority ->
        when {
            settling?.isActive == true -> 0
            budget.warmConcurrency == 0 -> 0
            priority != WarmupPriority.REACHABLE && onScreen.runningCallsCount() > 0 -> 0
            budget.constrained -> CONSTRAINED_JOBS
            else -> MAX_JOBS
        }
    }

    init {
        onScreen.idleCallback = Runnable { scope.launch { queue.resume() } }
    }

    override fun onVisible(item: MediaItem) {
        if (showsHero()) queue.submit(item.key, WarmupPriority.VISIBLE) { storeHero(item) }
    }

    /** Focus moved: hold new work until it rests again. */
    fun onFocusMoved() {
        settling?.cancel()
        settling = scope.launch {
            delay(SETTLE_MS)
            settling = null
            queue.resume()
        }
    }

    override fun onReachable(items: List<MediaItem>) {
        if (!showsHero()) return
        // Reversed: within a priority the queue takes the newest first.
        items.asReversed().forEach { item ->
            queue.submit(item.key, WarmupPriority.REACHABLE) {
                // Downloaded in the background first even when it is wanted now,
                // so the decode reads from disk and the connection the posters
                // are arriving on never carries a backdrop for a neighbour.
                storeHero(item)
                if (!budget.constrained) decodeHero(item)
            }
        }
    }

    /** The first cards of a row the viewer has not scrolled to yet. */
    fun onRowAhead(items: List<MediaItem>) {
        items.take(CARDS_AHEAD).withIndex().reversed().forEach { (index, item) ->
            queue.submit(item.key, WarmupPriority.AHEAD) {
                val artwork = graph.media.resolveCardArtwork(item)
                val card = if (landscapeCards()) {
                    artwork.landscapeUrl ?: item.landscapeUrl ?: artwork.backdropUrl ?: item.backdropUrl
                } else {
                    artwork.posterUrl ?: item.posterUrl
                }
                card?.let { storeImage(it) }
                if (index < HEROES_AHEAD && showsHero()) storeHero(item)
            }
        }
    }

    private suspend fun storeHero(item: MediaItem) = eachHeroImage(item) { storeImage(it) }

    private suspend fun decodeHero(item: MediaItem) = eachHeroImage(item) { decodeHeroImage(context, it) }

    private suspend fun eachHeroImage(item: MediaItem, load: suspend (String) -> Unit) {
        val artwork = graph.media.resolveCardArtwork(item)
        coroutineScope {
            listOfNotNull(artwork.logoUrl, artwork.backdropUrl ?: item.backdropUrl)
                .map { url -> async { load(url) } }
                .awaitAll()
        }
    }

    private val backgroundFetcher =
        OkHttpNetworkFetcherFactory(callFactory = { graph.network.backgroundImageClient })

    /** Downloads [url] into the disk cache without spending a decode or any memory on it. */
    private suspend fun storeImage(url: String) {
        SingletonImageLoader.get(context).execute(
            ImageRequest.Builder(context)
                .data(url)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .fetcherFactory(backgroundFetcher, Uri::class)
                .decoderFactory { _, _, _ -> Decoder { DecodeResult(ColorImage(), isSampled = false) } }
                .build(),
        )
    }

    private companion object {
        /** Under the hero's own settle, so its images are ready when it asks. */
        const val SETTLE_MS = 120L
        const val MAX_JOBS = 4
        const val CONSTRAINED_JOBS = 2
        const val QUEUE_CAPACITY = 96
        const val CARDS_AHEAD = 6
        const val HEROES_AHEAD = 2
    }
}

/** Fetches and decodes [url] into Coil's caches, without drawing it anywhere. */
internal suspend fun decodeHeroImage(context: Context, url: String) {
    val metrics = context.resources.displayMetrics
    SingletonImageLoader.get(context).execute(
        ImageRequest.Builder(context)
            .data(url)
            // Never larger than the screen: fanart.tv originals can be 4K.
            .size(metrics.widthPixels, metrics.heightPixels)
            // Inexact, or Coil *upscales* a w1280 backdrop to the full 4K
            // screen — slow, and a bitmap the hero's own `AsyncImage` (itself
            // inexact) then can't reuse, so it decoded everything twice. This
            // keeps the source size, which that request takes straight from
            // the memory cache.
            .precision(Precision.INEXACT)
            .build(),
    )
}
