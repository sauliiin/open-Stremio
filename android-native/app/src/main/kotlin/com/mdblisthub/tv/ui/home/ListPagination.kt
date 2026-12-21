package com.mdblisthub.tv.ui.home

private const val LIST_PREFETCH_REMAINING = 15

/** Start the next page when the focused card has 15 or fewer loaded cards after it. */
internal fun shouldPrefetchListPage(
    focusedIndex: Int,
    loadedCount: Int,
    totalCount: Int,
): Boolean {
    if (focusedIndex !in 0 until loadedCount) return false
    if (totalCount > 0 && loadedCount >= totalCount) return false
    return loadedCount - focusedIndex - 1 <= LIST_PREFETCH_REMAINING
}
