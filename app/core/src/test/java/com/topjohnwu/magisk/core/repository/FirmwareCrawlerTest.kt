package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.model.GooglebookRecoveryJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FirmwareCrawlerTest {
    private val factory = "https://dl.google.com/dl/android/aosp/shiba-"
    private val page = """
        <h2 id="shiba">Factory images for Pixel 8</h2>
        <table>
        <tr><td>14.0 (UD1A.230803.022.A5)</td><td><a href="${factory}ud1a.230803.022.a5.zip">Link</a></td></tr>
        <tr><td>15.0 (B.123)</td><td><a href="${factory}b.123.zip">Link</a></td></tr>
        </table>
        <h2 id="angler">Factory images for Nexus 6P</h2>
        <table><tr><td>8.0</td><td><a href="https://dl.google.com/dl/android/aosp/angler-8.zip">Link</a></td></tr></table>
    """.trimIndent()

    @Test
    fun prefersAnExactBuildAndNeverSubstitutesAnotherDevice() {
        val specific = FirmwareCrawler.pixel(page, "shiba", "Pixel 8", "UD1A.230803.022.A5")
        assertEquals("${factory}ud1a.230803.022.a5.zip", specific?.url)
        assertEquals("Pixel 8 • 14.0 (UD1A.230803.022.A5)", specific?.description)
        assertEquals("${factory}b.123.zip", FirmwareCrawler.pixel(page, "shiba", "Pixel 8", "B.123")?.url)
        assertNull(FirmwareCrawler.pixel(page, "shiba", "Pixel 8", "UD1A.230803.022"))
        assertNull(FirmwareCrawler.pixel(page, "angler", "Nexus 6P", ""))
        assertNull(FirmwareCrawler.pixel(page, "unknown", "Pixel", ""))
        assertNull(FirmwareCrawler.pixel(page.replace("dl.google.com", "example.org"), "shiba", "Pixel 8", ""))
        assertNull(FirmwareCrawler.pixel("Terms and conditions", "shiba", "Pixel 8", ""))
    }

    @Test
    fun unknownOrAmbiguousPixelBuildsRequireManualSelection() {
        fun match(html: String, build: String = "B.123") =
            FirmwareCrawler.pixel(html, "shiba", "Pixel 8", build)
        for (id in listOf("", " ", "unknown", "B.12", "123")) assertNull(match(page, id))
        val original = """<a href="${factory}b.123.zip">Link</a>"""
        val other = """<a href="${factory}b.123-alt.zip">Alternative</a>"""
        assertNull(match(page.replace(original, original + other)))
        assertNull(match(page.replace("14.0 (UD1A.230803.022.A5)", "15.0 (B.123)")))
        assertNull(match(page + page))
        assertEquals("${factory}b.123.zip", match(page.replace(original, original + original))?.url)
    }

    @Test
    fun choosesStableGooglebookRecoveryForTheDevice() {
        val url = "https://dl.google.com/device/recovery/lapis-user/1/recovery.zip"
        val candidate = GooglebookRecoveryJson(
            device = "lapis", model = "Googlebook", channel = "STABLE",
            dateupdated = "2026-12-03", url = url
        )
        val images = listOf(
            candidate,
            candidate.copy(channel = "BETA", dateupdated = "2026-12-04", url = "$url.other"),
            candidate.copy(dateupdated = "2026-12-01", url = "$url.older"),
            candidate.copy(device = "mica", dateupdated = "2026-12-05", url = "$url.wrong")
        )
        assertEquals(url, FirmwareCrawler.googlebook(images, "lapis", "Googlebook")?.url)
        assertNull(FirmwareCrawler.googlebook(images, "not-listed", "Googlebook"))
        assertNull(FirmwareCrawler.googlebook(listOf(candidate.copy(url = "http://example.org")), "lapis", ""))
    }

    @Test
    fun prioritizesBoardIdentityAndRejectsConflictingLatestImagesInAnyOrder() {
        val base = "https://dl.google.com/device/recovery/lapis-user"
        val exact = GooglebookRecoveryJson(
            device = "lapis", model = "ASUS Googlebook 14", channel = "STABLE",
            dateupdated = "2026-12-15", previousVersionGeneration = 5,
            url = "$base/17068098/recovery.zip"
        )
        val fallback = exact.copy(device = "", dateupdated = "2026-12-16", url = "$base/2/recovery.zip")
        val tied = exact.copy(url = "$base/3/recovery.zip")
        fun select(vararg images: GooglebookRecoveryJson) =
            FirmwareCrawler.googlebook(images.toList(), "LAPIS", exact.model)?.url
        assertEquals(exact.url, select(exact, fallback))
        assertEquals(exact.url, select(fallback, exact))
        assertEquals(fallback.url, select(fallback))
        assertEquals(exact.url, select(exact, exact))
        assertNull(select(exact, tied))
        assertNull(select(tied, exact))
        assertNull(select(fallback, fallback.copy(url = tied.url)))
        assertEquals(tied.url, select(tied.copy(previousVersionGeneration = 6), exact))
        assertNull(select(exact.copy(target = "mica-user")))
        assertNull(select(exact.copy(url = exact.url.replace("lapis-user", "mica-user"))))
        assertNull(select(exact.copy(url = "$base/../mica-user/1/recovery.zip")))
        assertNull(select(exact.copy(url = "$base/%2e%2e/mica-user/1/recovery.zip")))
        assertNull(select(exact.copy(url = "http://example.org"), fallback))
    }
}
