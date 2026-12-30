package com.topjohnwu.magisk.ui.log

import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.AsyncLoadViewModel
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.core.ktx.timeFormatStandard
import com.topjohnwu.magisk.core.ktx.toTime
import com.topjohnwu.magisk.core.model.su.SuLog
import com.topjohnwu.magisk.core.repository.LogRepository
import com.topjohnwu.magisk.core.repository.RuntimeLog
import com.topjohnwu.magisk.core.su.SuEvents
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogViewModel internal constructor(
    private val readLogs: suspend () -> Pair<RuntimeLog, List<SuLog>>,
    private val clearFile: ((Boolean) -> Unit) -> Unit,
    private val clearHistory: suspend () -> Unit,
) : AsyncLoadViewModel() {

    constructor(repo: LogRepository) : this(
        readLogs = {
            val raw = repo.fetchMagiskLogs()
            val history = if (Info.env.isActive) repo.fetchSuLogs() else emptyList()
            raw to history
        },
        clearFile = { done -> repo.clearMagiskLogs { done(it.isSuccess) } },
        clearHistory = repo::clearLogs,
    ) {
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        viewModelScope.launch {
            SuEvents.logUpdated.debounce(500).collect { reload() }
        }
    }

    data class UiState(
        val loading: Boolean = true,
        val failed: Boolean = false,
        val fromFile: Boolean = false,
        val magiskLog: String = "",
        val magiskLogEntries: List<MagiskLogEntry> = emptyList(),
        val suLogs: List<SuLog> = emptyList(),
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    override suspend fun doLoadWork() {
        val snapshot = try {
            withContext(Dispatchers.Default) {
                val (log, history) = readLogs()
                UiState(
                    loading = false,
                    fromFile = log.fromFile,
                    magiskLog = log.text,
                    magiskLogEntries = MagiskLogParser.parse(log.text),
                    suLogs = history,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _uiState.value.copy(loading = false, failed = true)
        }
        // A cancelled parse can still finish. Publish only after returning
        // to the main dispatcher, which also handles clear completions.
        currentCoroutineContext().ensureActive()
        _uiState.value = snapshot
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
        val log = uiState.value
        if (log.failed || log.loading) return
        viewModelScope.launch(Dispatchers.IO) {
            val filename = "kitsune_log_%s.log".format(
                System.currentTimeMillis().toTime(timeFormatStandard))
            val message = MediaStoreUtils.saveLogFile(filename) {
                it.write("${Info.env.versionString} (${Info.env.versionCode})\n\n")
                it.write(log.magiskLog)
            }
            showSnackbar(message)
        }
    }

    private fun cleared(removeRows: (UiState) -> UiState) {
        // Export reads the same raw text. Drop it with its rows before a
        // replacement read can suspend, and supersede any pre-clear read.
        _uiState.update(removeRows)
        reload()
        showSnackbar(R.string.logs_cleared)
    }

    fun clearMagiskLog() {
        if (!uiState.value.fromFile || uiState.value.failed) return
        clearFile { success ->
            viewModelScope.launch {
                if (success) {
                    cleared { it.copy(magiskLog = "", magiskLogEntries = emptyList()) }
                } else {
                    showSnackbar(R.string.failure)
                    startLoading()
                }
            }
        }
    }

    fun clearLog() = viewModelScope.launch {
        try {
            clearHistory()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            showSnackbar(R.string.failure)
            return@launch
        }
        cleared { it.copy(suLogs = emptyList()) }
    }
}
