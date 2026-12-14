package com.topjohnwu.magisk.ui.log

import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.AsyncLoadViewModel
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.ktx.timeFormatStandard
import com.topjohnwu.magisk.core.ktx.toTime
import com.topjohnwu.magisk.core.model.su.SuLog
import com.topjohnwu.magisk.core.repository.LogRepository
import com.topjohnwu.magisk.core.su.SuEvents
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogViewModel(
    private val repo: LogRepository
) : AsyncLoadViewModel() {

    init {
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        viewModelScope.launch {
            SuEvents.logUpdated.debounce(500).collect { reload() }
        }
    }

    data class UiState(
        val loading: Boolean = true,
        val magiskLog: String = "",
        val magiskLogEntries: List<MagiskLogEntry> = emptyList(),
        val suLogs: List<SuLog> = emptyList(),
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    override suspend fun doLoadWork() {
        withContext(Dispatchers.Default) {
            val magiskLogRaw = repo.fetchMagiskLogs()
            val suLogs = if (Info.env.isActive) repo.fetchSuLogs() else emptyList()
            val entries = MagiskLogParser.parse(magiskLogRaw)
            _uiState.update { it.copy(
                loading = false,
                magiskLog = magiskLogRaw,
                magiskLogEntries = entries,
                suLogs = suLogs,
            ) }
        }
    }

    fun saveDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val filename = "kitsune_diagnostics_%s.json".format(
                System.currentTimeMillis().toTime(timeFormatStandard))
            val message = MediaStoreUtils.saveLogFile(filename) {
                it.write(com.topjohnwu.magisk.core.model.ManagerDiagnostics.collect().toString(2))
            }
            showSnackbar(message)
        }
    }

    fun saveMagiskLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val filename = "kitsune_log_%s.log".format(
                System.currentTimeMillis().toTime(timeFormatStandard))
            val message = MediaStoreUtils.saveLogFile(filename) {
                it.write("${Info.env.versionString} (${Info.env.versionCode})\n\n")
                it.write(uiState.value.magiskLog)
            }
            showSnackbar(message)
        }
    }

    fun clearMagiskLog() = repo.clearMagiskLogs { result ->
        showSnackbar(if (result.isSuccess) R.string.logs_cleared else R.string.failure)
        startLoading()
    }

    fun clearLog() = viewModelScope.launch {
        repo.clearLogs()
        showSnackbar(R.string.logs_cleared)
        startLoading()
    }
}
