package com.mdblisthub.tv.ui.home

import com.mdblisthub.tv.core.model.MediaDetail
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.ui.home.ShelfState.EMPTY
import com.mdblisthub.tv.ui.home.ShelfState.HAS_CARDS
import com.mdblisthub.tv.ui.home.ShelfState.LOADING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeArrivalTest {

    @Test
    fun `nothing is called empty before the local stores answer`() {
        assertEquals(EmptyHome.LOADING, emptyHomeState(null, syncComplete = false))
        assertEquals(EmptyHome.LOADING, emptyHomeState(null, syncComplete = true))
    }

    @Test
    fun `stored rows still on their way are loading, not missing`() {
        val local = LocalRows(linked = true, any = true, visible = true)
        assertEquals(EmptyHome.LOADING, emptyHomeState(local, syncComplete = false))
    }

    @Test
    fun `a linked account without rows waits for the sync before saying so`() {
        val local = LocalRows(linked = true, any = false, visible = false)
        assertEquals(EmptyHome.LOADING, emptyHomeState(local, syncComplete = false))
        assertEquals(EmptyHome.NO_ROWS, emptyHomeState(local, syncComplete = true))
    }

    @Test
    fun `hidden rows and a missing account are known without the network`() {
        val hidden = LocalRows(linked = true, any = true, visible = false)
        val unlinked = LocalRows(linked = false, any = false, visible = false)
        assertEquals(EmptyHome.ALL_HIDDEN, emptyHomeState(hidden, syncComplete = false))
        assertEquals(EmptyHome.UNLINKED, emptyHomeState(unlinked, syncComplete = false))
    }

    @Test
    fun `down waits for a loading shelf above the first one with cards`() {
        assertFalse(firstShelfSettled(sequenceOf(EMPTY, LOADING, HAS_CARDS)))
        assertTrue(firstShelfSettled(sequenceOf(EMPTY, HAS_CARDS, LOADING)))
        assertTrue(firstShelfSettled(sequenceOf(EMPTY, EMPTY)))
    }

    @Test
    fun `genres follow the app language and never show a raw identifier`() {
        val item = MediaItem(
            tmdbId = 1,
            type = MediaType.MOVIE,
            title = "Duna",
            genres = listOf("science-fiction"),
        )
        val detail = MediaDetail(
            tmdbId = 1,
            type = MediaType.MOVIE,
            title = "Duna",
            genres = listOf("Ficção científica"),
        )
        assertEquals(listOf("Ficção científica"), heroGenres(item, detail))
        assertEquals(listOf("Science fiction"), heroGenres(item, null))
    }
}
