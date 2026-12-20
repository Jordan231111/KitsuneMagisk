package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Config.Value.BETA_CHANNEL
import com.topjohnwu.magisk.core.Config.Value.CUSTOM_CHANNEL
import com.topjohnwu.magisk.core.Config.Value.DEBUG_CHANNEL
import com.topjohnwu.magisk.core.Config.Value.DEFAULT_CHANNEL
import com.topjohnwu.magisk.core.Config.Value.STABLE_CHANNEL
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.data.RawUrl
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.update.UpdateClient
import retrofit2.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import timber.log.Timber
import java.io.IOException

private fun selectedUpdateUrl(client: UpdateClient): String =
    when (Config.updateChannel) {
        DEFAULT_CHANNEL -> client.metadataBase + client.defaultChannel + ".json"
        STABLE_CHANNEL -> client.metadataBase + "stable.json"
        BETA_CHANNEL -> client.metadataBase + "beta.json"
        CUSTOM_CHANNEL -> Config.customChannelUrl
        DEBUG_CHANNEL -> throw IOException("Debug builds have no public update channel")
        else -> throw IOException("Unknown update channel")
    }

internal fun fetchUpdateMetadata(client: UpdateClient) = selectedUpdateUrl(client).let { url ->
    client.fetch(url, UpdateClient.channelForUrl(url))
}

internal fun selectedUpdateChannel(client: UpdateClient): String = UpdateClient.channelForUrl(selectedUpdateUrl(client))

class NetworkService(
    private val raw: RawUrl,
) {
    suspend fun fetchUpdate(): UpdateInfo? = try {
        runInterruptible(Dispatchers.IO) {
            val metadata = fetchUpdateMetadata(VerifiedUpdates.client(com.topjohnwu.magisk.core.AppContext))
            UpdateInfo(metadata.versionName, metadata.versionCode, metadata.manager.url,
                metadata.notes, metadata.envelope, metadata.channel, metadata.expiresAt)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e)
        null
    }

    // Home and the install dialog start together. Both need the same signed
    // envelope, even when the installed signer makes that envelope ineligible.
    suspend fun fetchUpdate(version: Int): UpdateInfo? =
        Info.fetchUpdate(this)?.takeIf { it.versionCode == version }

    private inline fun <T> wrap(factory: () -> T): T {
        return try {
            factory()
        } catch (e: HttpException) {
            throw IOException(e)
        }
    }

    suspend fun fetchGooglebookRecovery() = wrap {
        raw.fetchGooglebookRecoveryJson(Const.Url.GOOGLEBOOK_RECOVERY_URL)
    }

    // Fetch files
    suspend fun fetchFile(url: String) = wrap { raw.fetchFile(url) }
    suspend fun fetchString(url: String) = wrap { raw.fetchString(url) }
    suspend fun fetchModuleJson(url: String) = wrap { raw.fetchModuleJson(url) }
}
