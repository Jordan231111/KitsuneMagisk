package com.topjohnwu.magisk.ui.home

import android.widget.Toast
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.AsyncLoadViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.download.DownloadEngine
import com.topjohnwu.magisk.core.ktx.await
import com.topjohnwu.magisk.core.ktx.reboot
import com.topjohnwu.magisk.core.ktx.openWebLink
import com.topjohnwu.magisk.core.ktx.toast
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.repository.NetworkService
import com.topjohnwu.magisk.core.tasks.MagiskInstaller
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.topjohnwu.magisk.core.R as CoreR

internal class SafeModeSelection(
    private val scope: CoroutineScope,
    private val read: suspend () -> Boolean,
    private val write: suspend (Boolean) -> Unit,
    private val onFailure: () -> Unit
) {
    enum class State { UNKNOWN, READING, OFF, ON, SAVING }

    private val current = MutableStateFlow(State.UNKNOWN)
    val state = current.asStateFlow()

    fun refresh() = submit(null)

    fun toggle() {
        when (current.value) {
            State.ON -> submit(false)
            State.OFF -> submit(true)
            else -> return
        }
    }

    private fun submit(enabled: Boolean?) {
        if (current.value == State.READING || current.value == State.SAVING) return
        current.value = if (enabled == null) State.READING else State.SAVING
        scope.launch {
            try {
                // SettingsDao.put verifies the stored value before returning.
                if (enabled != null) write(enabled)
                current.value = if (enabled ?: read()) State.ON else State.OFF
            } catch (_: java.io.IOException) {
                current.value = State.UNKNOWN
                onFailure()
            }
        }
    }
}

// Replacing a slow stale request must not wait for its network timeout.
// Returning from another page may reuse an active check. Recreating the
// same page must not retry a completed rejection.
internal class HomeRefresh(private val start: () -> Unit, private val replace: () -> Unit) {
    private var lastRevision: Long? = null
    private var returning = false

    fun visible(revision: Long) {
        if (lastRevision != revision) {
            lastRevision = revision
            replace()
        } else if (returning) {
            start()
        }
        returning = false
    }

    fun hidden(recreating: Boolean) {
        returning = !recreating
    }
}

class HomeViewModel(
    private val svc: NetworkService
) : AsyncLoadViewModel() {

    enum class State {
        LOADING, INVALID, OUTDATED, UP_TO_DATE
    }

    data class UiState(
        val isNoticeVisible: Boolean = Config.safetyNotice,
        val appState: State = State.LOADING,
        val managerRemoteVersion: String = "",
        val showUninstall: Boolean = false,
        val managerUpdate: UpdateInfo? = null,
        val showManagerInstall: UpdateInfo? = null,
        val showLoading: Boolean = false,
        val envFixCode: Int = 0,
        val magiskState: State = computeMagiskState(),
        val magiskInstalledVersion: String = computeMagiskInstalledVersion(),
        val managerInstalledVersion: String = computeManagerInstalledVersion(),
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()
    val managerProgress = DownloadEngine.managerProgress
    internal val safeMode = SafeModeSelection(
        viewModelScope,
        read = { Config.settingsDB.safeModeEnabled() },
        write = { Config.settingsDB.put(Config.Key.BOOTLOOP, if (it) 2 else 0) },
        onFailure = { showSnackbar(CoreR.string.hide_operation_error) }
    )
    private var envCheckJob: Job? = null

    val magiskState get() = _uiState.value.magiskState
    val magiskInstalledVersion get() = _uiState.value.magiskInstalledVersion
    val managerInstalledVersion get() = _uiState.value.managerInstalledVersion

    companion object {
        private var checkedEnv = false

        fun computeMagiskState() = when {
            Info.isRooted && Info.env.isUnsupported -> State.OUTDATED
            !Info.env.isActive -> State.INVALID
            !Info.env.matchesApp -> State.OUTDATED
            else -> State.UP_TO_DATE
        }

        fun computeMagiskInstalledVersion() = Info.env.run {
            if (isActive)
                "$versionString ($versionCode)" + if (isDebug) " (D)" else ""
            else
                ""
        }

        fun computeManagerInstalledVersion() =
            "${BuildConfig.APP_VERSION_NAME} (${BuildConfig.APP_VERSION_CODE})" +
                if (BuildConfig.DEBUG) " (D)" else ""
    }

    internal val refresh = HomeRefresh(::startLoading, ::reload)

    suspend fun loadWhileVisible() {
        Info.updateRevision.collect { refresh.visible(it) }
    }

    override suspend fun doLoadWork() {
        _uiState.update {
            it.copy(
                appState = State.LOADING,
                magiskState = computeMagiskState(),
                magiskInstalledVersion = computeMagiskInstalledVersion(),
                managerInstalledVersion = computeManagerInstalledVersion(),
            )
        }
        if (!checkedEnv && magiskState != State.INVALID && envCheckJob?.isActive != true) {
            envCheckJob = viewModelScope.launch { ensureEnv() }
        }
        val revision = Info.updateRevision.value
        val update = Info.fetchUpdate(svc, expectedRevision = revision)
        if (revision != Info.updateRevision.value) return
        update?.apply {
            val isDebug = Config.updateChannel == Config.Value.DEBUG_CHANNEL
            _uiState.update {
                it.copy(
                    appState = if (BuildConfig.APP_VERSION_CODE < versionCode) State.OUTDATED else State.UP_TO_DATE,
                    managerUpdate = this,
                    managerRemoteVersion = "$version ($versionCode)" + if (isDebug) " (D)" else ""
                )
            }
        } ?: run {
            _uiState.update { it.copy(appState = State.INVALID, managerRemoteVersion = "", managerUpdate = null) }
        }
    }

    fun onLinkPressed(link: String) = AppContext.openWebLink(link)

    fun onDeletePressed() {
        _uiState.update { it.copy(showUninstall = true) }
    }

    fun onUninstallConsumed() {
        _uiState.update { it.copy(showUninstall = false) }
    }

    fun onManagerPressed() {
        when (_uiState.value.appState) {
            State.LOADING -> showSnackbar(CoreR.string.loading)
            State.INVALID -> startLoading()
            else -> _uiState.update { it.copy(showManagerInstall = it.managerUpdate) }
        }
    }

    fun onManagerInstallConsumed() {
        _uiState.update { it.copy(showManagerInstall = null) }
    }

    fun onEnvFixConsumed() {
        _uiState.update { it.copy(envFixCode = 0) }
    }

    fun restoreImages() {
        if (_uiState.value.showLoading) return
        viewModelScope.launch {
            val success = withLoading { MagiskInstaller.Restore().exec() }
            showSnackbar(if (success) CoreR.string.restore_done else CoreR.string.restore_fail)
        }
    }

    fun fixEnv() {
        if (_uiState.value.showLoading) return
        viewModelScope.launch {
            val success = withLoading { MagiskInstaller.FixEnv().exec() }
            AppContext.toast(
                if (success) CoreR.string.reboot_delay_toast else CoreR.string.setup_fail,
                Toast.LENGTH_LONG
            )
            if (success) {
                // The reboot toast has been shown; don't let leaving the app cancel it
                withContext(NonCancellable) {
                    delay(5000)
                    reboot()
                }
            }
        }
    }

    private suspend fun <R> withLoading(block: suspend () -> R): R {
        _uiState.update { it.copy(showLoading = true) }
        try {
            return block()
        } finally {
            _uiState.update { it.copy(showLoading = false) }
        }
    }

    fun hideNotice() {
        Config.safetyNotice = false
        _uiState.update { it.copy(isNoticeVisible = false) }
    }

    private suspend fun ensureEnv() {
        val version = "'" + Info.env.versionString.replace("'", "'\\''") + "'"
        val identity = Info.env.identity
        val cmd = "env_check $version ${Info.env.versionCode}" +
            if (identity == null) "" else " ${identity.protocolVersion} ${identity.buildId}"
        val code = Shell.cmd(cmd).await().code
        if (code != 0) {
            _uiState.update { it.copy(envFixCode = code) }
        }
        checkedEnv = true
    }
}
