package com.mdblisthub.tv.ui.home

import com.mdblisthub.tv.core.model.MediaDetail
import com.mdblisthub.tv.core.model.MediaItem

/** What this device already knows about the account's rows, before any network answers. */
internal data class LocalRows(
    val linked: Boolean,
    /** Any row at all, hidden ones included. */
    val any: Boolean,
    val visible: Boolean,
)

/** What to show in place of the rows when there are none on screen. */
internal enum class EmptyHome { LOADING, UNLINKED, ALL_HIDDEN, NO_ROWS }

/**
 * Tells "there is nothing" from "nothing has arrived yet".
 *
 * Every row list starts out empty and fills a beat later, so the lists alone
 * cannot: read by themselves they announced "no lists available", with a
 * button to Addons, over an account that was merely still loading.
 *
 * [local] is null until the local stores have answered for the first time.
 */
internal fun emptyHomeState(local: LocalRows?, syncComplete: Boolean): EmptyHome = when {
    local == null -> EmptyHome.LOADING
    // Stored rows on their way to the screen.
    local.visible && !syncComplete -> EmptyHome.LOADING
    !local.linked -> EmptyHome.UNLINKED
    local.any -> EmptyHome.ALL_HIDDEN
    !syncComplete -> EmptyHome.LOADING
    else -> EmptyHome.NO_ROWS
}

/** How far a row has got towards having cards the remote can land on. */
internal enum class ShelfState { LOADING, EMPTY, HAS_CARDS }

/**
 * Whether Down from the hero would reach the shelf that belongs there.
 *
 * A row with no cards yet takes no focus, so before this holds a press skips
 * the rows still loading and lands on whichever happened to load first.
 */
internal fun firstShelfSettled(shelves: Sequence<ShelfState>): Boolean =
    shelves.firstOrNull { it != ShelfState.EMPTY } != ShelfState.LOADING

/**
 * The genres the hero writes: TMDB's names, which follow the app's language.
 *
 * A list's own are mdblist's identifiers ("science-fiction"), always in
 * English, so they only stand in for a title TMDB gave none for.
 */
internal fun heroGenres(item: MediaItem, detail: MediaDetail?): List<String> =
    detail?.genres.orEmpty().filter { it.isNotBlank() }.ifEmpty {
        item.genres.filter { it.isNotBlank() }
            .map { it.replace('-', ' ').replaceFirstChar(Char::uppercaseChar) }
    }
