package com.topjohnwu.magisk.ui.flash

import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.ktx.reboot
import com.topjohnwu.magisk.core.ktx.synchronized
import com.topjohnwu.magisk.core.ktx.timeFormatStandard
import com.topjohnwu.magisk.core.ktx.toTime
import com.topjohnwu.magisk.core.tasks.FileInputControl
import com.topjohnwu.magisk.core.tasks.FlashZip
import com.topjohnwu.magisk.core.tasks.MagiskInstaller
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.appendLineOnMain
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.superuser.CallbackList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import com.topjohnwu.magisk.core.R as CoreR

// Construction can acquire a shell before the installer's own error handling starts.
internal suspend fun runTerminalOperation(operation: suspend () -> Boolean): Boolean = try {
    withContext(Dispatchers.IO) { operation() }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Timber.e(e, "Terminal operation failed")
    false
}

class FlashViewModel : BaseViewModel() {

    enum class State(@StringRes val resultLabel: Int) {
        FLASHING(CoreR.string.flashing),
        SUCCESS(CoreR.string.done),
        FAILED(CoreR.string.failure),
        CANCELLED(CoreR.string.file_operation_cancelled);

        // Reading a source, including inspection of a recovery disk, never
        // flashes a device. A terminal result wins over a stale input flag.
        @StringRes
        fun statusLabel(reading: Boolean) =
            if (reading && this == FLASHING) CoreR.string.loading else resultLabel
    }

    private val _flashState = MutableStateFlow(State.FLASHING)
    val flashState: StateFlow<State> = _flashState.asStateFlow()

    internal val input = FileInputControl(interactiveRecovery = true)
    val canCancelInput = input.canCancel

    private var restoredOutputName: String? = null
    val outputName get() = input.outputName ?: restoredOutputName
    fun cancelInput() = input.cancel()

    private val _showReboot = MutableStateFlow(Info.isRooted)
    val showReboot: StateFlow<Boolean> = _showReboot.asStateFlow()

    var flashAction: String = ""
    var flashUri: Uri? = null
    internal val isFileOperation
        get() = flashAction == Const.Value.PATCH_FILE || flashAction == Const.Value.DOWNLOAD
    private var started = false

    var emulator: TerminalEmulator? = null
        private set
    private val emulatorReady = CompletableDeferred<TerminalEmulator>()

    fun onEmulatorCreated(emu: TerminalEmulator) {
        if (emulator !== emu) {
            synchronized(logItems) { logItems.toList() }.forEach { emu.appendLineOnMain(it) }
        }
        emulator = emu
        emulatorReady.complete(emu)
    }

    private val logItems = mutableListOf<String>().synchronized()
    private val outItems = object : CallbackList<String>() {
        override fun onAddElement(e: String?) {
            e ?: return
            emulator?.appendLineOnMain(e)
            if (!e.startsWith('\r')) logItems.add(e)
        }
    }

    // --- Actions ---

    fun startFlashing(fileId: String? = null) {
        if (started) return
        started = true
        val action = flashAction
        val uri = flashUri

        viewModelScope.launch {
            val emu = emulatorReady.await()
            _showReboot.value = when (action) {
                Const.Value.UNINSTALL, Const.Value.FLASH_INACTIVE_SLOT,
                Const.Value.PATCH_FILE, Const.Value.DOWNLOAD -> false
                else -> _showReboot.value
            }
            val success = try {
                runTerminalOperation {
                    val installer = when (action) {
                        Const.Value.FLASH_ZIP -> {
                            if (uri == null) return@runTerminalOperation false
                            FlashZip(uri, outItems, logItems) { runSuCommand(emu, it) }
                        }
                        Const.Value.UNINSTALL -> MagiskInstaller.Uninstall(outItems, logItems)
                        Const.Value.FLASH_MAGISK -> if (Info.isEmulator)
                            MagiskInstaller.Emulator(outItems, logItems)
                        else
                            MagiskInstaller.Direct(outItems, logItems)
                        Const.Value.FLASH_INACTIVE_SLOT -> MagiskInstaller.SecondSlot(outItems, logItems)
                        Const.Value.FLASH_SYSTEM_MODE ->
                            MagiskInstaller.SystemMode(uri?.toString(), outItems, logItems)
                        Const.Value.RECOVER_SYSTEM_MODE -> MagiskInstaller.SystemModeRecovery(outItems, logItems)
                        Const.Value.PATCH_FILE -> {
                            if (uri == null) return@runTerminalOperation false
                            MagiskInstaller.Patch(uri, outItems, logItems, inputControl = input)
                        }
                        Const.Value.DOWNLOAD -> {
                            if (uri == null) return@runTerminalOperation false
                            MagiskInstaller.Download(uri.toString(), outItems, logItems, inputControl = input)
                        }
                        else -> return@runTerminalOperation false
                    }
                    installer.exec()
                }
            } catch (cancelled: CancellationException) {
                if (!input.cancelled) throw cancelled
                // The installer has closed the source and released its operation lock.
                outItems.add("! File operation cancelled")
                if (isFileOperation && fileId != null) {
                    withCompletionStore { save(fileId, CompletedFile(State.CANCELLED, null)) }
                }
                _flashState.value = State.CANCELLED
                return@launch
            }
            if (isFileOperation && fileId != null) {
                val state = if (success) State.SUCCESS else State.FAILED
                withCompletionStore { save(fileId, CompletedFile(state, input.outputName)) }
            }
            onResult(success)
        }
    }

    fun recoverAfterProcessDeath(fileResult: State?, fileId: String? = null) {
        if (started) return
        started = true
        _showReboot.value = false
        if (isFileOperation && fileId != null) {
            viewModelScope.launch {
                val completed = withCompletionStore { read(fileId) }
                restoreResult(completed?.state ?: fileResult, completed?.name)
            }
        } else {
            restoreResult(fileResult, null)
        }
    }

    private fun restoreResult(fileResult: State?, name: String?) {
        if (isFileOperation && fileResult != null && fileResult != State.FLASHING) {
            outItems.add(AppContext.getString(fileResult.resultLabel))
            restoredOutputName = name
            if (name != null) outItems.add(name)
            _flashState.value = fileResult
            return
        }
        outItems.add("! The installer process was interrupted")
        if (flashAction == Const.Value.FLASH_SYSTEM_MODE ||
            flashAction == Const.Value.RECOVER_SYSTEM_MODE || Info.isSystemMode) {
            outItems.add("! Reboot once to verify or recover System Mode before another installation")
        } else {
            outItems.add("! Check the device state before reopening the requested action")
        }
        onResult(false)
    }

    private fun onResult(success: Boolean) {
        _flashState.value = if (success) State.SUCCESS else State.FAILED
        if (success && flashAction == Const.Value.FLASH_INACTIVE_SLOT) {
            outItems.add(AppContext.getString(com.topjohnwu.magisk.core.R.string.ota_restart))
        }
    }

    fun saveLog() {
        viewModelScope.launch {
            // The terminal buffer and its geometry are confined to the UI thread.
            val transcript = if (flashAction == Const.Value.FLASH_ZIP) emulator?.screen?.transcriptText else null
            val name = "magisk_install_log_%s.log".format(
                System.currentTimeMillis().toTime(timeFormatStandard)
            )
            val message = withContext(Dispatchers.IO) {
                MediaStoreUtils.saveLogFile(name) { writer ->
                    if (transcript != null) {
                        writer.write(transcript)
                    } else {
                        synchronized(logItems) { logItems.toList() }.forEach {
                            writer.write(it)
                            writer.newLine()
                        }
                    }
                }
            }
            showSnackbar(message)
        }
    }

    fun restartPressed() = reboot()
}
