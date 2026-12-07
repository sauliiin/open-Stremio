package com.mdblisthub.tv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun releaseTagComparisonAcceptsTheRepositoriesTagFormat() {
        assertEquals(1, compareVersions("v.0.6.5", "0.5.9"))
        assertEquals(0, compareVersions("v.0.6.5", "0.6.5"))
        assertEquals(-1, compareVersions("v.0.6.5", "0.7.0"))
        assertNull(compareVersions("latest", "0.7.0"))
    }

    @Test
    fun matchingAbiIsPreferredOverUniversal() {
        val universal = asset("app-universal-release.apk")
        val arm64 = asset("app-arm64-v8a-release.apk")
        val x86 = asset("app-x86-release.apk")

        assertEquals(arm64, selectApkAsset(listOf(universal, x86, arm64), listOf("arm64-v8a")))
    }

    @Test
    fun universalIsUsedWhenTheDeviceAbiIsNotPublished() {
        val arm64 = asset("app-arm64-v8a-release.apk")
        val universal = asset("app-universal-release.apk")

        assertEquals(universal, selectApkAsset(listOf(arm64, universal), listOf("riscv64")))
    }

    @Test
    fun latestReleaseRedirectYieldsTheTag() {
        assertEquals(
            "v.1.1.41",
            releaseTagFromUrl("https://github.com/sauliiin/open-Stremio/releases/tag/v.1.1.41"),
        )
        assertEquals("v 2", releaseTagFromUrl("https://github.com/o/r/releases/tag/v%202/?x=1"))
        // No release yet: GitHub redirects to the list, not to a tag.
        assertNull(releaseTagFromUrl("https://github.com/sauliiin/open-Stremio/releases"))
    }

    @Test
    fun expandedAssetsPairEachApkWithItsOwnDigest() {
        val x86 = "a0a2aa9903066c6426e4fbbb93b01e09da87cf79b32dde45550cd451470cd8b3"
        val arm = "4efb931580c26c8c6a448a0238e649c8026d1eed3b5833105d58d9fad248bb56"
        val html = """
            <ul>
            <li class="Box-row d-flex"><div><span>
              <a href="/sauliiin/open-Stremio/releases/download/v.1.1.41/app-armeabi-v7a-release.apk" rel="nofollow">
              <span class="text-bold">app-armeabi-v7a-release.apk</span></a></span></div>
              <div><span class="Truncate-text">sha256:$arm</span>
              <clipboard-copy value="sha256:$arm"></clipboard-copy></div></li>
            <li class="Box-row d-flex"><div><span>
              <a href="/sauliiin/open-Stremio/releases/download/v.1.1.41/app-x86-release.apk" rel="nofollow">
              <span class="text-bold">app-x86-release.apk</span></a></span></div>
              <div><span class="Truncate-text">sha256:$x86</span></div></li>
            <li class="Box-row d-flex"><div><span>
              <a href="/sauliiin/open-Stremio/archive/refs/tags/v.1.1.41.zip" rel="nofollow">
              Source code</a></span></div></li>
            </ul>
        """.trimIndent()

        val assets = parseReleaseAssetsHtml(html)

        assertEquals(listOf("app-armeabi-v7a-release.apk", "app-x86-release.apk"), assets.map { it.name })
        assertEquals(listOf(arm, x86), assets.map { it.sha256 })
        assertEquals(
            "https://github.com/sauliiin/open-Stremio/releases/download/v.1.1.41/app-x86-release.apk",
            assets[1].downloadUrl,
        )
    }

    @Test
    fun anApkWithoutAVisibleDigestIsListedButUnverified() {
        val html = """<li><a href="/o/r/releases/download/v1/app-universal-release.apk">x</a></li>"""

        val asset = parseReleaseAssetsHtml(html).single()

        assertEquals("app-universal-release.apk", asset.name)
        assertNull(asset.sha256)
    }

    @Test
    fun releasePageNotesBecomeTheSameBulletsAsTheMarkdown() {
        val html = """
            <div class="Box-body"><div data-pjax="true" data-test-selector="body-content" class="markdown-body tmp-my-3"><ul>
            <li>Fixed the <strong>autotrailer</strong> &amp; its fallback</li>
            <li>Settings &#8594; Themes &quot;Autotrailer&quot; <div class="x">nested</div></li>
            </ul>
            </div><div class="footer">not notes</div></div>
        """.trimIndent()

        assertEquals(
            "• Fixed the autotrailer & its fallback\n• Settings → Themes \"Autotrailer\" nested",
            releaseNotesFromHtml(html),
        )
        assertNull(releaseNotesFromHtml("<div class=\"Box\">no body here</div>"))
    }

    @Test
    fun releaseNotesAreConvertedFromMarkdownToReadableText() {
        val markdown = """
            <!-- generated -->
            ## What changed

            - Added **Croatian** subtitles
            - Read the [full notes](https://example.test/notes)
        """.trimIndent()

        assertEquals(
            "What changed\n\n• Added Croatian subtitles\n• Read the full notes",
            formatReleaseNotes(markdown),
        )
        assertNull(formatReleaseNotes("   "))
    }

    private fun asset(name: String) = ReleaseAsset(
        name = name,
        downloadUrl = "https://example.test/$name",
        size = 1L,
        sha256 = null,
    )
}
