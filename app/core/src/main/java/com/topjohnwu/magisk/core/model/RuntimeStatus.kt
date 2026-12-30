package com.topjohnwu.magisk.core.model

import com.topjohnwu.magisk.core.RuntimeIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface RuntimeReply {
    data object NoAccess : RuntimeReply
    data object Unavailable : RuntimeReply
    data class Answered(val identity: RuntimeIdentity) : RuntimeReply
}

data class InstallationRecord(val state: String, val visibleFiles: Boolean = false) {
    val canRecover get() = state in ManagerDiagnostics.transactionStates && state != "UNINSTALLED"
}

data class RuntimeStatus(
    val reply: RuntimeReply? = null,
    val lastKnown: RuntimeIdentity? = null,
    val record: InstallationRecord? = null,
) {
    val current get() = (reply as? RuntimeReply.Answered)?.identity
    val awaitingBoot get() = record?.state == "COMMITTED"
    val canCheckEnvironment get() = current?.isCompatible == true &&
        (record?.state == "ABSENT" || record?.state == "BOOT_VERIFIED")
}

// The service can read the journal while the daemon is unavailable, and vice versa.
class RuntimeMonitor(
    private val scope: CoroutineScope,
    initial: RuntimeIdentity?,
    private val readRuntime: suspend () -> RuntimeReply,
    private val readRecord: suspend () -> InstallationRecord,
) {
    private val current = MutableStateFlow(RuntimeStatus(lastKnown = initial))
    val status = current.asStateFlow()
    private var refreshJob: Job? = null

    fun refresh() {
        refreshJob?.cancel()
        current.update { RuntimeStatus(lastKnown = it.lastKnown) }
        refreshJob = scope.launch {
            launch {
                val reply = readRuntime()
                ensureActive()
                current.update { it.copy(reply = reply,
                    lastKnown = (reply as? RuntimeReply.Answered)?.identity ?: it.lastKnown) }
            }
            launch {
                val record = readRecord()
                ensureActive()
                current.update { it.copy(record = record) }
            }
        }
    }
}
