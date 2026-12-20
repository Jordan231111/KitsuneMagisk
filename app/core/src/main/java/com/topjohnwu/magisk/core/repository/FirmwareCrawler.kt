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
            if (device.isBlank()) return null
            val stable = list.filter { it.channel.equals("stable", ignoreCase = true) }
            val matching = stable.filter { it.device.equals(device, ignoreCase = true) }.ifEmpty {
                if (model.isBlank()) return null
                stable.filter { it.device.isEmpty() && it.model.equals(model, ignoreCase = true) }
            }
            val order = compareBy<GooglebookRecoveryJson> { it.dateupdated }
                .thenBy { it.previousVersionGeneration }
            val recovery = matching.maxWithOrNull(order) ?: return null
            // Catalog order cannot decide between two different recovery files.
            val target = "${device.lowercase()}-user"
            val ambiguous = matching.any {
                order.compare(it, recovery) == 0 &&
                    (it.url != recovery.url || it.target.isNotEmpty() && it.target != target)
            }
            if (ambiguous) return null
            val uri = runCatching { URI(recovery.url) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host != "dl.google.com" ||
                uri.userInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null ||
                !uri.rawPath.matches(Regex("/device/recovery/${Regex.escape(target)}/[0-9]+/recovery[.]zip"))
            ) return null
            val details = listOf(recovery.model.ifEmpty { recovery.name }, recovery.buildidentifier)
                .filter { it.isNotBlank() }.joinToString(" • ")
            return Candidate(recovery.url, details, true)
        }

        fun pixel(html: String, device: String, model: String, buildId: String): Candidate? {
            if (device.isBlank() || !model.startsWith("Pixel", ignoreCase = true)) return null
            if (buildId.isBlank() || buildId.equals("unknown", ignoreCase = true)) return null
            val section = Regex(
                """<h2\b[^>]*\bid="${Regex.escape(device)}"[^>]*>.*?</h2>\s*<table\b[^>]*>(.*?)</table>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
            ).findAll(html).singleOrNull()?.groupValues?.get(1) ?: return null
            val row = Regex("""<tr\b[^>]*>\s*<td[^>]*>([^<]+)</td>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
            val link = Regex("""href="(https://dl\.google\.com/dl/android/aosp/${Regex.escape(device)}-[^"/]+\.zip)"""")
            val requested = Regex("""(?<![A-Za-z0-9.])${Regex.escape(buildId)}(?![A-Za-z0-9.])""",
                RegexOption.IGNORE_CASE)
            var candidate: Candidate? = null
            for (match in row.findAll(section)) {
                val version = match.groupValues[1].trim().replace("&amp;", "&").replace("&quot;", "\"")
                if (!requested.containsMatchIn(version)) continue
                for (item in link.findAll(match.groupValues[2])) {
                    val url = item.groupValues[1]
                    if (candidate != null && candidate.url != url) return null
                    candidate = Candidate(url, "$model • $version", false)
                }
            }
            return candidate
        }
    }
}
