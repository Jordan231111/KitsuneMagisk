package com.topjohnwu.magisk.ui.settings

import androidx.annotation.MainThread
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.JobService
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.model.HideFailure
import com.topjohnwu.magisk.core.model.HidePolicy
import com.topjohnwu.magisk.core.model.HideStatus
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.magisk.ui.navigation.Route
import com.topjohnwu.magisk.view.Shortcuts
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel internal constructor(
    private val readStatus: suspend () -> HideStatus = HidePolicy::status,
    private val saveSetting: suspend (String, String?) -> HideStatus = HidePolicy::configure
) : BaseViewModel() {

    data class HideUiState(
        val status: HideStatus? = null,
        val failure: Int? = null,
        val reading: Boolean = false,
        val busy: Boolean = false
    )

    private val _hideState = MutableStateFlow(HideUiState())
    val hideState = _hideState.asStateFlow()
    private var refreshJob: Job? = null

    @MainThread
    fun refreshHide() {
        if (hideState.value.busy || refreshJob?.isActive == true) return
        val previous = hideState.value
        _hideState.value = previous.copy(reading = true)
        refreshJob = viewModelScope.launch {
            val next = try {
                HideUiState(status = readStatus())
            } catch (e: HideFailure) {
                previous.copy(failure = e.messageRes)
            } catch (_: SecurityException) {
                previous.copy(failure = R.string.policy_read_failed)
            }
            // A cancelled read can still return a result or an error from blocking I/O.
            ensureActive()
            _hideState.value = next
        }
    }

    @MainThread
    fun configureHide(operation: String, value: String? = null) {
        val previous = hideState.value.copy(reading = false)
        if (previous.busy || previous.failure != null || previous.status?.ready != true) return
        refreshJob?.cancel()
        _hideState.value = previous.copy(busy = true)
        viewModelScope.launch {
            var next = previous
            try {
                next = HideUiState(status = saveSetting(operation, value))
            } catch (e: HideFailure) {
                val message = if (operation == "disable" && e.code == 8 && previous.status.isSuList)
                    R.string.sulist_disable_required else e.messageRes
                next = previous.copy(failure = message)
                showSnackbar(message)
            } catch (_: SecurityException) {
                next = previous.copy(failure = R.string.hide_operation_error)
            } finally {
                _hideState.value = next
            }
        }
    }

    data class AppSettings(
        val channel: Int = Config.updateChannelIndex,
        val customUrl: String = Config.customChannelUrl,
        val checkUpdates: Boolean = Config.checkUpdate,
        val scheduleFailed: Boolean = JobService.scheduleFailed,
        val dnsOverHttps: Boolean = Config.doh,
        val downloadDir: String = Config.downloadDir,
        val randomName: Boolean = Config.randName
    )

    private val _appSettings = MutableStateFlow(AppSettings())
    val appSettings = _appSettings.asStateFlow()

    fun resumeAppSettings() {
        if (JobService.scheduleFailed) JobService.schedule(AppContext)
        refreshAppSettings()
    }

    fun refreshAppSettings() {
        _appSettings.value = AppSettings()
    }

    /** Return false when the UI still needs a URL. Dismissing the dialog
     * must leave the previous channel and its verified metadata intact. */
    fun selectChannel(channel: Int): Boolean {
        if (channel == Config.Value.CUSTOM_CHANNEL && Config.customChannelUrl.isBlank()) return false
        Config.updateChannel = channel
        refreshAppSettings()
        return true
    }

    fun saveCustomUrl(url: String) {
        Config.customChannelUrl = url.trim()
        if (Config.updateChannel != Config.Value.CUSTOM_CHANNEL)
            Config.updateChannel = Config.Value.CUSTOM_CHANNEL
        refreshAppSettings()
    }

    fun setUpdateChecks(enabled: Boolean) {
        Config.checkUpdate = enabled
        refreshAppSettings()
    }

    fun setDnsOverHttps(enabled: Boolean) {
        Config.doh = enabled
        refreshAppSettings()
    }

    fun setDownloadDir(value: String): Boolean {
        if (MediaStoreUtils.downloadPathPreview(value) == null) return false
        Config.downloadDir = value
        refreshAppSettings()
        return true
    }

    fun setRandomName(enabled: Boolean) {
        Config.randName = enabled
        refreshAppSettings()
    }

    fun navigateToDenyList() {
        navigateTo(Route.DenyList)
    }

    fun requestAddShortcut() {
        Shortcuts.addHomeIcon(AppContext)
    }

    fun createHosts() {
        viewModelScope.launch {
            val created = RootUtils.addSystemlessHosts()
            showSnackbar(if (created) R.string.settings_hosts_toast else R.string.failure)
        }
    }

    fun notifyZygiskChange() {
        if (Config.zygisk != Info.isZygiskEnabled) showSnackbar(R.string.reboot_apply_change)
    }
}
