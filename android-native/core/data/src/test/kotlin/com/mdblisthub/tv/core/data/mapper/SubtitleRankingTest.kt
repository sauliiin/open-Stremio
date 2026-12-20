package com.mdblisthub.tv.core.data.mapper

import com.mdblisthub.tv.core.model.SubtitleOption
import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleRankingTest {

    private fun option(key: String, url: String, lang: String = "por") = SubtitleOption(
        key = key,
        addon = "Wyzie",
        label = lang,
        lang = lang,
        url = url,
    )

    @Test
    fun `files sharing one id still get distinct keys`() {
        // Wyzie hands different files back under the same id; the picker's
        // LazyColumn crashed on the repeated key as soon as both rows showed.
        val ranked = listOf(
            option("wyzie#1962618710", "https://sub.example/a.srt"),
            option("wyzie#1962618710", "https://sub.example/b.srt"),
            option("wyzie#1962618710", "https://sub.example/c.srt"),
        ).rankSubtitles()

        assertEquals(3, ranked.size)
        assertEquals(ranked.size, ranked.map { it.key }.toSet().size)
    }

    @Test
    fun `a suffixed key never collides with a real one`() {
        val ranked = listOf(
            option("x", "https://sub.example/1.srt"),
            option("x~2", "https://sub.example/2.srt"),
            option("x", "https://sub.example/3.srt"),
        ).rankSubtitles()

        assertEquals(3, ranked.map { it.key }.toSet().size)
    }

    @Test
    fun `the same file under two ids is still listed once`() {
        val ranked = listOf(
            option("a", "https://sub.example/same.srt"),
            option("b", "https://sub.example/same.srt"),
        ).rankSubtitles()

        assertEquals(listOf("a"), ranked.map { it.key })
    }
}
