package com.topjohnwu.magisk.ui.module

import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.ktx.timeFormatStandard
import com.topjohnwu.magisk.core.ktx.toTime
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.appendLineOnMain
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.magisk.ui.flash.runTerminalOperation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.topjohnwu.magisk.core.R as CoreR

internal fun moduleActionCommand(id: String): String? {
    if (!id.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]*"))) return null
    return "cd /data/adb/modules/$id && sh ./action.sh"
}

class ActionViewModel internal constructor(
    private val runAction: (TerminalEmulator, String) -> Boolean = ::runSuCommand
) : BaseViewModel() {

    enum class State(@StringRes val resultLabel: Int?) {
        RUNNING(null), SUCCESS(CoreR.string.done), FAILED(CoreR.string.failure)
    }

    private var started = false

    private val _actionState = MutableStateFlow(State.RUNNING)
    val actionState: StateFlow<State> = _actionState.asStateFlow()

    var actionId: String = ""
    var actionName: String = ""

    var emulator: TerminalEmulator? = null
        private set
    private val emulatorReady = CompletableDeferred<TerminalEmulator>()

    fun onEmulatorCreated(emu: TerminalEmulator) {
        emulator = emu
        emulatorReady.complete(emu)
    }

    fun recoverAfterProcessDeath() {
        if (started) return
        started = true
        _actionState.value = State.FAILED
        viewModelScope.launch {
            val emu = emulatorReady.await()
            emu.appendLineOnMain("! Action interrupted. Check the module before running it again.")
        }
    }

    fun startRunAction() {
        if (started) return
        started = true
        val command = moduleActionCommand(actionId)
        if (command == null) {
            _actionState.value = State.FAILED
            return
        }
        viewModelScope.launch {
            val emu = emulatorReady.await()
            val success = runTerminalOperation { runAction(emu, command) }
            _actionState.value = if (success) State.SUCCESS else State.FAILED
        }
    }

    fun saveLog() {
        viewModelScope.launch {
            val transcript = emulator?.screen?.transcriptText ?: return@launch showSnackbar(CoreR.string.log_save_failed)
            val name = "%s_action_log_%s.log".format(
                actionName,
                System.currentTimeMillis().toTime(timeFormatStandard)
            )
            val message = withContext(Dispatchers.IO) {
                MediaStoreUtils.saveLogFile(name) { writer -> writer.write(transcript) }
            }
            showSnackbar(message)
        }
    }
}
