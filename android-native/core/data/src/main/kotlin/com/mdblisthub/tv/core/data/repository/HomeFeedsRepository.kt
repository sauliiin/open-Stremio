package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.HomeFeedCache
import com.mdblisthub.tv.core.data.SessionStore
import com.mdblisthub.tv.core.data.UiPreferencesStore
import com.mdblisthub.tv.core.data.repository.source.HomeFeedSource
import com.mdblisthub.tv.core.model.AppError
import com.mdblisthub.tv.core.model.CoreText
import com.mdblisthub.tv.core.model.LibraryProvider
import com.mdblisthub.tv.core.model.requireOrFail
import com.mdblisthub.tv.core.model.MdblistHomeFeed
import com.mdblisthub.tv.core.model.MdblistHomeFeedItem
import com.mdblisthub.tv.core.model.MdblistHomeFeedKeys
import com.mdblisthub.tv.core.network.dto.FirebaseCatalogPreferenceDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * The four account-native home rows that are not user-created lists.
 *
 * Which account answers for them is a setting — see [LibraryProvider] — but
 * everything after the network call is the same either way: the artwork pass,
 * the ownership guard, and the rename/hide/delete customizations. Only
 * [HomeFeedSource] differs between providers.
 */
class HomeFeedsRepository internal constructor(
    private val mdblist: HomeFeedSource,
    private val trakt: HomeFeedSource,
    private val simkl: HomeFeedSource,
    private val preferences: UiPreferencesStore,
    private val session: SessionStore,
    private val media: MediaRepository,
    private val cache: HomeFeedCache,
) {
    /** Content is account-scoped; a previous account's rows must never bleed into a new session. */
    private val content = MutableStateFlow(OwnedFeedContent())

    private val restoreGate = Mutex()
    private var restored = false

    /** Brings back the last launch's rows, once, and never over fresher ones. */
    private suspend fun restore() = restoreGate.withLock {
        if (restored) return@withLock
        val apiKey = session.currentKey()
        // Not marked as done: the account may still be signing in.
        if (apiKey.isBlank()) return@withLock
        val owner = ownerKey(preferences.currentLibraryProvider(), apiKey)
        val items = withContext(Dispatchers.IO) { cache.read(owner) }
        if (items != null) {
            content.compareAndSet(OwnedFeedContent(), OwnedFeedContent(ownerKey = owner, items = items))
        }
        restored = true
    }

    private suspend fun persist() {
        val current = content.value
        // Signing out clears the file; a refresh ending after that must not refill it.
        if (current.ownerKey != ownerKey(preferences.currentLibraryProvider(), session.currentKey())) return
        withContext(Dispatchers.IO) { cache.write(current.ownerKey, current.items) }
    }

    /**
     * Feed customizations deliberately share the catalog-preference envelope.
     * Both are stable string-keyed home rows, so this gives these feeds Google
     * cloud sync without introducing a second, incompatible Firebase shape.
     */
    fun observeFeeds(): Flow<List<MdblistHomeFeed>> = combine(
        session.apiKey,
        preferences.libraryProvider,
        session.catalogPreferences,
        content,
    ) { apiKey, provider, catalogPreferences, content ->
        // The mdblist key still gates the app as a whole: it is what signs the
        // user in, and Trakt only ever replaces where these four rows come
        // from. No key, no home.
        if (apiKey.isBlank()) return@combine emptyList()

        val loaded = content.ownerKey == ownerKey(provider, apiKey)
        val items = content.items.takeIf { loaded }.orEmpty()
        val byKey = catalogPreferences.associateBy { it.key }
        defaults().mapNotNull { default ->
            if (provider == LibraryProvider.SIMKL && default.key == MdblistHomeFeedKeys.RECENTLY_ADDED) {
                return@mapNotNull null
            }
            val preference = byKey[default.key]
            if (preference?.deleted == true) return@mapNotNull null
            default.copy(
                name = preference?.name ?: default.originalName,
                position = preference?.position,
                hidden = preference?.hidden ?: false,
                items = items[default.key].orEmpty(),
                loaded = loaded,
            )
        }
    }.onStart { restore() }

    suspend fun refresh() {
        val apiKey = session.currentKey()
        if (apiKey.isBlank()) return
        restore()

        val provider = preferences.currentLibraryProvider()
        val owner = ownerKey(provider, apiKey)
        val loaded = when (provider) {
            LibraryProvider.TRAKT -> trakt
            LibraryProvider.SIMKL -> simkl
            LibraryProvider.MDBLIST -> mdblist
        }.load(FEED_LIMIT)

        if (ownerKey(preferences.currentLibraryProvider(), session.currentKey()) != owner) return
        val rows = loaded.mapValues { (key, items) ->
            val old = content.value.takeIf { it.ownerKey == owner }?.items?.get(key).orEmpty()
                .associateBy { it.media.key }
            items.take(FEED_LIMIT).map { item ->
                val previous = old[item.media.key]?.media
                if (previous == null) item else item.copy(media = item.media.copy(
                    posterUrl = item.media.posterUrl ?: previous.posterUrl,
                    landscapeUrl = item.media.landscapeUrl ?: previous.landscapeUrl,
                    backdropUrl = item.media.backdropUrl ?: previous.backdropUrl,
                    tmdbScore = previous.tmdbScore,
                ))
            }
        }
        val previous = content.value.takeIf { it.ownerKey == owner }?.items.orEmpty()
        content.value = OwnedFeedContent(ownerKey = owner, items = previous + rows)

        coroutineScope {
            rows.map { (key, items) ->
                async { key to withArtwork(items) }
            }.awaitAll()
        }.forEach { (key, items) ->
            if (ownerKey(preferences.currentLibraryProvider(), session.currentKey()) != owner) {
                return@forEach
            }
            val current = content.value.takeIf { it.ownerKey == owner }?.items.orEmpty()
            // A dismissal or a newer refresh can change a row while its artwork is loading.
            if (current[key] === rows[key]) {
                content.value = OwnedFeedContent(ownerKey = owner, items = current + (key to items))
            }
        }
        persist()
    }

    private val artworkGate = Semaphore(ARTWORK_CONCURRENCY)

    private suspend fun withArtwork(items: List<MdblistHomeFeedItem>): List<MdblistHomeFeedItem> = coroutineScope {
        items.take(ARTWORK_WARM_ITEMS).map { item ->
            async {
                artworkGate.withPermit {
                    val art = media.resolveCardArtwork(item.media)
                    item.copy(media = item.media.copy(
                        posterUrl = item.media.posterUrl ?: art.posterUrl,
                        landscapeUrl = art.landscapeUrl ?: item.media.landscapeUrl,
                        backdropUrl = art.backdropUrl ?: item.media.backdropUrl,
                        releaseDate = art.releaseDate ?: item.media.releaseDate,
                        status = art.status ?: item.media.status,
                        tmdbScore = art.tmdbScore ?: item.media.tmdbScore,
                    ))
                }
            }
        }.awaitAll() + items.drop(ARTWORK_WARM_ITEMS)
    }

    /**
     * Drops the rows the previous provider filled, so the home does not show
     * one account's watchlist under another's name for the seconds before the
     * refresh lands. Cheap: clearing the owner is enough, since
     * [observeFeeds] already discards content whose owner does not match.
     */
    fun onProviderChanged() {
        content.value = OwnedFeedContent()
        cache.clear()
    }

    /** Removes an abandoned show from Up Next immediately, ahead of the next network refresh. */
    suspend fun dismissFromUpNext(tmdbId: Int, imdbId: String?) {
        val owner = ownerKey(preferences.currentLibraryProvider(), session.currentKey())
        val current = content.value
        if (current.ownerKey != owner) return

        val remaining = current.items[MdblistHomeFeedKeys.UP_NEXT].orEmpty().filterNot { item ->
            (tmdbId > 0 && item.media.tmdbId == tmdbId) ||
                (imdbId != null && item.media.imdbId == imdbId)
        }
        content.value = current.copy(
            items = current.items + (MdblistHomeFeedKeys.UP_NEXT to remaining),
        )
        persist()
    }

    suspend fun toggleVisibility(feed: MdblistHomeFeed, hidden: Boolean) = runCatching {
        updatePreference(feed) { it.copy(hidden = hidden) }
    }

    suspend fun rename(feed: MdblistHomeFeed, rawName: String) = runCatching {
        val name = rawName.trim()
        requireOrFail(name.isNotEmpty()) { AppError.NameRequired }
        updatePreference(feed) {
            it.copy(name = name.takeUnless { value -> value == feed.originalName })
        }
    }

    suspend fun delete(feed: MdblistHomeFeed) = runCatching {
        updatePreference(feed) { it.copy(deleted = true) }
    }

    private suspend fun updatePreference(
        feed: MdblistHomeFeed,
        transform: (FirebaseCatalogPreferenceDto) -> FirebaseCatalogPreferenceDto,
    ) {
        val current = session.currentCatalogPreferences()
        val previous = current.firstOrNull { it.key == feed.key }
            ?: FirebaseCatalogPreferenceDto(
                key = feed.key,
                position = feed.position,
                hidden = feed.hidden,
            )
        session.saveCatalogPreferences(
            current.filterNot { it.key == feed.key } + transform(previous),
        )
    }

    /**
     * Who the cached rows belong to. The provider is part of it, not just the
     * key, so flipping the setting invalidates the cache on its own — without
     * that, mdblist rows would keep showing until the Trakt refresh returned.
     */
    private fun ownerKey(provider: LibraryProvider, apiKey: String): String = "${provider.name}:$apiKey"

    private companion object {
        const val FEED_LIMIT = 50

        /** Same ceiling as the decoy-duration probe: a network+DB round trip per title, bounded. */
        const val ARTWORK_CONCURRENCY = 8
        const val ARTWORK_WARM_ITEMS = 12

        /**
         * A function, not a `val`. These names come from [CoreText], which
         * reads `Locale.getDefault()` live — freezing them into a `val` would
         * bake in whatever locale happened to be current the first time this
         * companion object was touched, which on a cold start can run before
         * `MainActivity` has mirrored the user's chosen language into the
         * process default at all.
         */
        fun defaults(): List<MdblistHomeFeed> = listOf(
            MdblistHomeFeed(
                key = MdblistHomeFeedKeys.UP_NEXT,
                name = CoreText.upNext,
                originalName = CoreText.upNext,
            ),
            MdblistHomeFeed(
                key = MdblistHomeFeedKeys.RECENTLY_ADDED,
                name = CoreText.recentlyAdded,
                originalName = CoreText.recentlyAdded,
            ),
            MdblistHomeFeed(
                key = MdblistHomeFeedKeys.WATCHLIST,
                name = CoreText.watchlist,
                originalName = CoreText.watchlist,
            ),
            MdblistHomeFeed(
                key = MdblistHomeFeedKeys.RECENTLY_WATCHED,
                name = CoreText.recentlyWatched,
                originalName = CoreText.recentlyWatched,
            ),
        )
    }
}

private data class OwnedFeedContent(
    val ownerKey: String = "",
    val items: Map<String, List<MdblistHomeFeedItem>> = emptyMap(),
)
