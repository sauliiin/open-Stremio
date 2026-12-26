package com.mdblisthub.tv.core.data

import com.mdblisthub.tv.core.model.MdblistHomeFeedItem
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeFeedCacheTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "feeds.json") }
    private val cache by lazy { HomeFeedCache(file) }
    private val rows = mapOf(
        "watchlist" to listOf(
            MdblistHomeFeedItem(
                media = MediaItem(tmdbId = 7, type = MediaType.SHOW, title = "Série", posterUrl = "p"),
                season = 2,
                episode = 5,
            ),
        ),
        "up-next" to emptyList(),
    )

    @Test
    fun `rows come back as they were written`() {
        cache.write("MDBLIST:key", rows)
        assertEquals(rows, cache.read("MDBLIST:key"))
    }

    @Test
    fun `another account or provider never sees them`() {
        cache.write("MDBLIST:key", rows)
        assertNull(cache.read("MDBLIST:other"))
        assertNull(cache.read("TRAKT:key"))
    }

    @Test
    fun `the api key is not written to the file`() {
        cache.write("MDBLIST:secret-key", rows)
        assertFalse(file.readText().contains("secret-key"))
    }

    @Test
    fun `a missing, damaged or cleared file is just an empty cache`() {
        assertNull(cache.read("MDBLIST:key"))
        file.writeText("{\"owner\":")
        assertNull(cache.read("MDBLIST:key"))
        cache.write("MDBLIST:key", rows)
        cache.clear()
        assertNull(cache.read("MDBLIST:key"))
    }
}
