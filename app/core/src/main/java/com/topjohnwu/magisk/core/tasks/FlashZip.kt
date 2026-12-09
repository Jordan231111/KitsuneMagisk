package com.topjohnwu.magisk.core.tasks

import android.net.Uri
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.ktx.writeTo
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.displayName
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.inputStream
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

// BusyBox checks deflated entries while extracting, but copies stored entries without a CRC check.
internal fun verifyStoredModuleEntries(file: File) {
    var remaining = file.length()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    ZipFile(file).use { zip ->
        for (entry in zip.entries()) {
            if (entry.method != ZipEntry.STORED) continue
            if (entry.size != entry.compressedSize || entry.size !in 0..remaining)
                throw ZipException("Invalid stored entry size")
            remaining -= entry.size
            val crc = CRC32()
            var length = 0L
            zip.getInputStream(entry).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    length += count
                    if (length > entry.size) throw ZipException("Invalid stored entry length")
                    crc.update(buffer, 0, count)
                }
            }
            if (length != entry.size || crc.value != entry.crc)
                throw ZipException("Stored entry failed verification")
        }
    }
}

open class FlashZip(
    private val mUri: Uri,
    private val console: MutableList<String>,
    private val logs: MutableList<String>
) {

    @Throws(IOException::class)
    private suspend fun flash(installDir: File): Boolean {
        val zipFile = File(installDir, "install.zip")
        console.add("- Copying zip to temp directory")
        try {
            mUri.inputStream().writeTo(zipFile)
        } catch (e: IOException) {
            console.add(if (e is FileNotFoundException) "! Invalid Uri" else "! Cannot copy to cache")
            throw e
        }
        try {
            verifyStoredModuleEntries(zipFile)
        } catch (e: IOException) {
            console.add("! Module ZIP is damaged or unreadable")
            throw e
        }

        try {
            val binary = File(installDir, "update-binary")
            AppContext.assets.open("module_installer.sh").use { it.writeTo(binary) }
        } catch (e: IOException) {
            console.add("! Unzip error")
            throw e
        }

        console.add("- Installing ${mUri.displayName}")

        val path = zipFile.path.replace("'", "'\\''")
        return Shell.cmd("sh $installDir/update-binary dummy 1 '$path'")
            .to(console, logs).exec().isSuccess
    }

    open suspend fun exec() = withContext(Dispatchers.IO) {
        val installDir = File(AppContext.cacheDir, "flash-${UUID.randomUUID()}")
        if (!installDir.mkdir()) {
            console.add("! Cannot create installer work directory")
            return@withContext false
        }
        try {
            if (!flash(installDir)) {
                console.add("! Installation failed")
                false
            } else {
                true
            }
        } catch (e: IOException) {
            Timber.e(e)
            false
        } catch (e: SecurityException) {
            console.add("! Cannot read the selected module ZIP")
            Timber.e(e)
            false
        } finally {
            installDir.deleteRecursively()
        }
    }
}
