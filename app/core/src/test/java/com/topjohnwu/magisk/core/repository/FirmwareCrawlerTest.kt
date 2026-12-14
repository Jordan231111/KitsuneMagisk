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
        assertEquals("${factory}b.123.zip", FirmwareCrawler.pixel(page, "shiba", "Pixel 8", "")?.url)
        assertNull(FirmwareCrawler.pixel(page, "shiba", "Pixel 8", "UD1A.230803.022"))
        assertNull(FirmwareCrawler.pixel(page, "angler", "Nexus 6P", ""))
        assertNull(FirmwareCrawler.pixel(page, "unknown", "Pixel", ""))
        assertNull(FirmwareCrawler.pixel(page.replace("dl.google.com", "example.org"), "shiba", "Pixel 8", ""))
        assertNull(FirmwareCrawler.pixel("Terms and conditions", "shiba", "Pixel 8", ""))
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
}
