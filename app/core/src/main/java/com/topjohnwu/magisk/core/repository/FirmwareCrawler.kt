package com.topjohnwu.magisk.core.repository

import android.os.Build
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.model.GooglebookRecoveryJson
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.net.URI

class FirmwareCrawler(private val svc: NetworkService) {
    data class Candidate(val url: String, val description: String, val openInBrowser: Boolean)

    suspend fun crawl(): Candidate? {
        try {
            if (Info.isGooglebook) {
                return googlebook(svc.fetchGooglebookRecovery(), Build.DEVICE, Build.MODEL)
            }
            if (Info.isPixel) {
                val page = Const.Url.PIXEL_FACTORY_IMAGES_URL
                // Google may require the owner to acknowledge its terms in a browser.
                val listing = svc.fetchString(page)
                return pixel(listing, Build.DEVICE, Build.MODEL, Build.ID)
                    ?: Candidate("$page#${Build.DEVICE}", "${Build.MODEL} • ${Build.ID}", true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Firmware catalog unavailable")
        }
        return null
    }

    internal companion object {
        fun googlebook(list: List<GooglebookRecoveryJson>, device: String, model: String): Candidate? {
            val matching = list.filter {
                it.channel.equals("stable", ignoreCase = true) &&
                    (it.device.isNotEmpty() && it.device.equals(device, ignoreCase = true) ||
                        it.device.isEmpty() && it.model.isNotEmpty() && it.model.equals(model, ignoreCase = true))
            }
            val recovery = matching.maxWithOrNull(
                compareBy<GooglebookRecoveryJson> { it.dateupdated }
                    .thenBy { it.previousVersionGeneration }
            ) ?: return null
            val uri = runCatching { URI(recovery.url) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host != "dl.google.com" ||
                uri.userInfo != null || uri.port != -1 || !uri.path.startsWith("/device/recovery/")
            ) return null
            val details = listOf(recovery.model.ifEmpty { recovery.name }, recovery.buildidentifier)
                .filter { it.isNotBlank() }.joinToString(" • ")
            return Candidate(recovery.url, details, true)
        }

        fun pixel(html: String, device: String, model: String, buildId: String): Candidate? {
            if (device.isBlank() || !model.startsWith("Pixel", ignoreCase = true)) return null
            val section = Regex(
                """<h2\b[^>]*\bid="${Regex.escape(device)}"[^>]*>.*?</h2>\s*<table\b[^>]*>(.*?)</table>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
            ).find(html)?.groupValues?.get(1) ?: return null
            val row = Regex("""<tr\b[^>]*>\s*<td[^>]*>([^<]+)</td>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
            val link = Regex("""href="(https://dl\.google\.com/dl/android/aosp/${Regex.escape(device)}-[^"/]+\.zip)"""")
            val requested = Regex("""(?<![A-Za-z0-9.])${Regex.escape(buildId)}(?![A-Za-z0-9.])""",
                RegexOption.IGNORE_CASE)
            return row.findAll(section).mapNotNull { match ->
                val version = match.groupValues[1].trim().replace("&amp;", "&").replace("&quot;", "\"")
                if (buildId.isNotEmpty() && !requested.containsMatchIn(version)) return@mapNotNull null
                val url = link.find(match.groupValues[2])?.groupValues?.get(1) ?: return@mapNotNull null
                Candidate(url, "$model • $version", false)
            }.lastOrNull()
        }
    }
}
