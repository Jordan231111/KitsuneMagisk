package com.topjohnwu.magisk.ui.settings

import androidx.annotation.MainThread
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.model.HideFailure
import com.topjohnwu.magisk.core.model.HidePolicy
import com.topjohnwu.magisk.core.model.HideStatus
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
        val busy: Boolean = false
    )

    private val _hideState = MutableStateFlow(HideUiState())
    val hideState = _hideState.asStateFlow()
    private var refreshJob: Job? = null

    @MainThread
    fun refreshHide() {
        if (hideState.value.busy || refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            val next = try {
                HideUiState(status = readStatus())
            } catch (e: HideFailure) {
                HideUiState(failure = e.messageRes)
            }
            // A cancelled read can still return a result or an error from blocking I/O.
            ensureActive()
            _hideState.value = next
        }
    }

    @MainThread
    fun configureHide(operation: String, value: String? = null) {
        val previous = hideState.value
        if (previous.busy) return
        refreshJob?.cancel()
        _hideState.value = previous.copy(busy = true)
        viewModelScope.launch {
            var next = previous
            try {
                next = HideUiState(status = saveSetting(operation, value))
            } catch (e: HideFailure) {
                val message = if (operation == "disable" && e.code == 8 && previous.status?.isSuList == true)
                    R.string.sulist_disable_required else e.messageRes
                next = previous.copy(failure = message)
                showSnackbar(message)
            } finally {
                _hideState.value = next
            }
        }
    }

    var authenticate: (onSuccess: () -> Unit) -> Unit = {}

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

    fun withAuth(action: () -> Unit) = authenticate(action)

    fun notifyZygiskChange() {
        if (Config.zygisk != Info.isZygiskEnabled) showSnackbar(R.string.reboot_apply_change)
    }
}
