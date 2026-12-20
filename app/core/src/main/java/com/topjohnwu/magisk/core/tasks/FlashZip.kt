package com.topjohnwu.magisk.core.tasks

import android.net.Uri
import androidx.core.net.toFile
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.ktx.copyAll
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.inputStream
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.moduleLabel
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

// A failed cleanup needs to be visible without replacing the outcome of the
// operation that already ran. The caller still owns the installer session.
internal fun cleanupInstallationFiles(console: MutableList<String>, remove: () -> Boolean) {
    val removed = try {
        remove()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Installer cleanup failed")
        false
    }
    if (!removed) console.add("! Could not remove temporary installation files")
}

class FlashZip(
    private val uri: Uri,
    console: MutableList<String>,
    logs: MutableList<String>,
    private val runInstaller: (String) -> Boolean = { Shell.cmd(it).to(console, logs).exec().isSuccess }
) : MagiskInstallImpl(console, logs) {

    private fun File.quoted() = "'" + absolutePath.replace("'", "'\\''") + "'"

    private suspend fun prepareZip(dir: File): File {
        if (uri.scheme == "file") return uri.toFile()
        console.add("- Copying zip to temp directory")
        val zip = File(dir, "install.zip")
        uri.inputStream().use { input -> zip.outputStream().use { input.copyAll(it) } }
        return zip
    }

    // Share the installer lock through preparation, execution and cleanup. Never remove
    // the backend's temporary files if the module command was not started.
    override suspend fun operations(): Boolean {
        val dir = File(AppContext.cacheDir, "flash")
        var created = false
        var started = false
        return try {
            if ((dir.exists() && !dir.deleteRecursively()) || !dir.mkdir()) {
                console.add("! Cannot prepare module workspace")
                return false
            }
            created = true
            val zip = prepareZip(dir)
            val binary = File(dir, "update-binary")
            AppContext.assets.open("module_installer.sh").use { script ->
                binary.outputStream().use { script.copyAll(it) }
            }
            console.add("- Installing ${uri.moduleLabel()}")
            currentCoroutineContext().ensureActive()
            started = true
            runInstaller("sh ${binary.quoted()} dummy 1 ${zip.quoted()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileNotFoundException) {
            console.add("! Cannot open module or installer file")
            false
        } catch (e: IOException) {
            console.add("! Cannot copy to cache")
            Timber.e(e)
            false
        } catch (e: Exception) {
            Timber.e(e)
            false
        } finally {
            if (created) cleanupInstallationFiles(console) {
                if (started) {
                    Shell.cmd("cd /", "rm -rf ${dir.quoted()} ${Const.TMPDIR}").exec().isSuccess
                } else {
                    dir.deleteRecursively()
                }
            }
        }
    }

    override suspend fun exec(): Boolean = super.exec().also {
        if (!it) console.add("! Installation failed")
    }
}
