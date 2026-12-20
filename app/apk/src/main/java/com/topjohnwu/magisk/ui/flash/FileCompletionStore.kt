package com.topjohnwu.magisk.ui.flash

import android.util.AtomicFile
import com.topjohnwu.magisk.core.AppContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

// Android may save the activity while a file is still being processed. Keep
// just one private completion, keyed to that task. Never store the input URI,
// directory, terminal contents or an installation request.
internal data class CompletedFile(val state: FlashViewModel.State, val name: String?)

internal class FileCompletionStore(private val storage: AtomicFile) {
    private fun generatedName(name: String?) = name?.takeIf {
        it.length <= 255 && it.matches(Regex("magisk_patched(?:-[0-9]+_[A-Za-z0-9]{5})?(?: \\([0-9]+\\))?\\.(?:img|tar)"))
    }

    @Synchronized
    fun save(id: String, result: CompletedFile) {
        require(id.isNotBlank() && result.state != FlashViewModel.State.FLASHING)
        val stream = storage.startWrite()
        try {
            val data = DataOutputStream(stream)
            data.writeUTF(id)
            data.writeUTF(result.state.name)
            data.writeUTF(if (result.state == FlashViewModel.State.SUCCESS) generatedName(result.name).orEmpty() else "")
            data.flush()
            storage.finishWrite(stream)
        } catch (failure: Throwable) {
            storage.failWrite(stream)
            throw failure
        }
    }

    @Synchronized
    fun read(id: String): CompletedFile? = try {
        DataInputStream(storage.openRead()).use { data ->
            if (data.readUTF() != id) return null
            val state = FlashViewModel.State.valueOf(data.readUTF())
            val name = data.readUTF()
            if (data.read() != -1 || state == FlashViewModel.State.FLASHING) return null
            CompletedFile(state, if (state == FlashViewModel.State.SUCCESS) generatedName(name) else null)
        }
    } catch (_: FileNotFoundException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private val fileCompletions by lazy {
    FileCompletionStore(AtomicFile(File(AppContext.noBackupFilesDir, "last-file-result")))
}

internal suspend fun <T> withCompletionStore(action: FileCompletionStore.() -> T): T? =
    withContext(Dispatchers.IO) {
        try {
            fileCompletions.action()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // A full or locked private directory must not undo a published output.
            Timber.w(failure, "File completion storage unavailable")
            null
        }
    }
