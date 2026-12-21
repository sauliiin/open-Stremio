package com.mdblisthub.tv.ui.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListPaginationTest {
    @Test
    fun requestsSecondPageOnTheThirtyFifthCard() {
        assertFalse(shouldPrefetchListPage(focusedIndex = 33, loadedCount = 50, totalCount = 310))
        assertTrue(shouldPrefetchListPage(focusedIndex = 34, loadedCount = 50, totalCount = 310))
    }

    @Test
    fun movesTheThresholdWhenAnotherPageArrives() {
        assertFalse(shouldPrefetchListPage(focusedIndex = 49, loadedCount = 100, totalCount = 310))
        assertFalse(shouldPrefetchListPage(focusedIndex = 83, loadedCount = 100, totalCount = 310))
        assertTrue(shouldPrefetchListPage(focusedIndex = 84, loadedCount = 100, totalCount = 310))
    }

    @Test
    fun usesTheCurrentCountForAPageCachedByAnOlderVersion() {
        assertFalse(shouldPrefetchListPage(focusedIndex = 23, loadedCount = 40, totalCount = 310))
        assertTrue(shouldPrefetchListPage(focusedIndex = 24, loadedCount = 40, totalCount = 310))
    }

    @Test
    fun ignoresEmptyRowsAndCompleteLists() {
        assertFalse(shouldPrefetchListPage(focusedIndex = 0, loadedCount = 0, totalCount = 310))
        assertFalse(shouldPrefetchListPage(focusedIndex = 49, loadedCount = 50, totalCount = 50))
        assertFalse(shouldPrefetchListPage(focusedIndex = 309, loadedCount = 310, totalCount = 310))
        assertTrue(shouldPrefetchListPage(focusedIndex = 34, loadedCount = 50, totalCount = 0))
    }
}
