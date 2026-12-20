package com.topjohnwu.magisk.core.utils

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream

@Suppress("DEPRECATION")
object MediaStoreUtils {

    private const val MAX_DISPLAY_NAME_LENGTH = 100
    private const val DISPLAY_NAME_QUERY_TIMEOUT_MS = 3000L

    private val cr get() = AppContext.contentResolver

    // Keep the stored preference as entered. Both managers have always treated it
    // as a suffix of Download, even when it starts or ends with a slash.
    const val MAX_DOWNLOAD_PATH = 4096
    private const val MAX_COMPONENT_BYTES = 255

    internal fun directorySuffix(name: String): String? {
        if (name.length >= MAX_DOWNLOAD_PATH || name.any { it.isISOControl() || it == '\\' }) return null
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." || it.toByteArray().size > MAX_COMPONENT_BYTES }) return null
        val suffix = parts.joinToString("/")
        return suffix.takeIf { it.toByteArray().size < MAX_DOWNLOAD_PATH }
    }

    // A preview must not resolve symlinks or touch the filesystem on every keystroke.
    fun downloadPathPreview(name: String): String? {
        val suffix = directorySuffix(name) ?: return null
        val storage = try {
            Environment.getExternalStorageDirectory()
        } catch (_: SecurityException) {
            return null
        } ?: return null
        return File(File(storage, Environment.DIRECTORY_DOWNLOADS), suffix).path
            .takeIf { it.toByteArray().size < MAX_DOWNLOAD_PATH }
    }

    fun fullPath(name: String): String =
        requireNotNull(downloadPathPreview(name)) { "Invalid download directory" }

    @RequiresApi(api = 30)
    @Throws(IOException::class)
    private fun insertFile(displayName: String, directory: String, pending: Boolean): MediaStoreFile {
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        if (pending) values.put(MediaStore.MediaColumns.IS_PENDING, 1)

        // When a file with the same name exists and was not created by us:
        // - Before Android 11, insert will return null
        // - On Android 11+, the system will automatically create a new name
        // Thus the reason to restrict this method call to API 30+
        val fileUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Can't insert $displayName.")

        try {
            return readDownload(fileUri, pending)
        } catch (failure: Throwable) {
            // The caller cannot remove an unfinished row until it receives a UriFile.
            runCatching {
                if (cr.delete(fileUri, null, null) != 1) throw IOException("Could not remove empty download")
            }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    internal class PublicationStateMismatch : IOException("Unexpected download publication state")

    @RequiresApi(30)
    private fun readDownload(fileUri: Uri, pending: Boolean): MediaStoreFile {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING)
        cr.query(fileUri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                val data = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA))
                val flag = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING))
                if (flag != (if (pending) 1 else 0)) throw PublicationStateMismatch()
                if (!data.isNullOrBlank()) return MediaStoreFile(id, data)
            }
        }
        throw IOException("Cannot verify download location and publication state")
    }

    @RequiresApi(api = 29)
    private fun queryFile(displayName: String, directory: String): UriFile? {
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA)
        // Before Android 10, we wrote the DISPLAY_NAME field when insert, so it can be used.
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} == ?"
        val selectionArgs = arrayOf(displayName)
        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        val query = cr.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection, selection, selectionArgs, sortOrder)
            ?: throw IOException("Cannot inspect existing downloads")
        query.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val data = cursor.getString(dataColumn)
                if (data.endsWith(directory + File.separator + displayName)) {
                    return MediaStoreFile(id, data)
                }
            }
        }
        return null
    }

    private fun downloadsDirectory(): File {
        val storage = Environment.getExternalStorageDirectory() ?: throw IOException("Storage unavailable")
        return File(storage, Environment.DIRECTORY_DOWNLOADS)
    }

    fun createOutput(name: String): UriFile =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
            createLocalOutput(downloadsDirectory(), name, Config.downloadDir)
        else createDownload(name, Config.downloadDir, pending = false)

    // Serialize MediaStore lookup and insertion, never the transfer itself.
    @RequiresApi(30)
    @Synchronized
    private fun createDownload(name: String, downloadDir: String, pending: Boolean): MediaStoreFile {
        val suffix = directorySuffix(downloadDir) ?: throw IOException("Invalid download directory")
        val directory = File(Environment.DIRECTORY_DOWNLOADS, suffix).path
        return reserveOutput(name) { candidate ->
            if (queryFile(candidate, directory) == null) insertFile(candidate, directory, pending) else null
        }
    }

    // Unlike a normal failure, process death bypasses finally. Never stream
    // an incomplete image or archive under the filename a user would flash.
    internal fun stageImage(name: String, downloadDir: String): PendingImage {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
            return stageLocalImage(downloadsDirectory(), name, downloadDir)
        val pending = createDownload(name, downloadDir, pending = true)
        // A collision can change the final name. Only the row URI survives publication unchanged.
        val published = object : UriFile by pending {
            override fun toString() = uri.toString()
        }
        return PendingImage(pending, lookup = { readDownload(pending.uri, pending = false) }) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (cr.update(pending.uri, values, null, null) != 1)
                throw IOException("Cannot publish the completed image")
            published
        }
    }

    internal fun stageLocalImage(downloads: File, name: String, downloadDir: String): PendingImage {
        val pending = createLocalOutput(downloads, ".$name.partial", downloadDir)
        return PendingImage(pending) {
            val target = createLocalOutput(downloads, name, downloadDir)
            try {
                if (!pending.file.renameTo(target.file)) throw IOException("Cannot publish the completed image")
            } catch (failure: Throwable) {
                runCatching {
                    if (!target.delete()) throw IOException("Cannot remove the empty image reservation")
                }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
            target
        }
    }

    internal class PendingImage(
        val staging: UriFile,
        private val lookup: (() -> UriFile)? = null,
        private val commit: () -> UriFile
    ) {
        private var closed = false

        fun publish(): UriFile {
            check(!closed)
            val published = commit()
            // Once published, even a cancelled lookup must not let discard() delete the file.
            closed = true
            return try {
                lookup?.invoke() ?: published
            } catch (e: CancellationException) {
                throw e
            } catch (e: PublicationStateMismatch) {
                // Keep reporting a failure if the provider explicitly says the row is still pending.
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not read the published image path")
                published
            }
        }

        fun discard(): Boolean {
            if (closed) return true
            return staging.delete().also { closed = it }
        }
    }

    internal fun createLocalOutput(downloads: File, name: String, downloadDir: String = ""): LegacyUriFile {
        val suffix = directorySuffix(downloadDir) ?: throw IOException("Invalid download directory")
        // Resolve the storage alias first. Neither Download itself nor an existing
        // subdirectory may redirect a write outside this storage volume's Download.
        val storage = downloads.absoluteFile.parentFile ?: throw IOException("Missing storage directory")
        val root = File(storage.canonicalFile, downloads.name)
        val parent = File(downloads, suffix)
        val resolved = parent.canonicalFile
        if (resolved != root && !resolved.path.startsWith(root.path + File.separator))
            throw IOException("Output directory is outside Downloads")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory)
            throw IOException("Cannot create download directory")
        return reserveOutput(name) { candidate ->
            if (parent.canonicalFile != resolved) throw IOException("Download directory changed")
            val file = File(parent, candidate)
            if (file.createNewFile()) LegacyUriFile(file) else null
        }
    }

    private inline fun <T : UriFile> reserveOutput(name: String, reserve: (String) -> T?): T {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name)
            throw IOException("Invalid output filename")
        val stem = name.substringBeforeLast('.')
        val extension = name.removePrefix(stem)
        for (i in 0..999) {
            val candidate = if (i == 0) name else "$stem ($i)$extension"
            reserve(candidate)?.let { return it }
        }
        throw IOException("No unused output filename available")
    }

    // Reserve a new destination before opening the stream. An open or close
    // failure must clean up only this transfer, just like a failed write.
    internal suspend fun writeOutput(
        name: String,
        create: (String) -> UriFile = ::createOutput,
        write: suspend (UriFile) -> Unit
    ): UriFile {
        currentCoroutineContext().ensureActive()
        val file = create(name)
        try {
            currentCoroutineContext().ensureActive()
            write(file)
            currentCoroutineContext().ensureActive()
            return file
        } catch (failure: Throwable) {
            runCatching {
                if (!file.delete()) throw IOException("Could not remove incomplete output")
            }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    suspend fun saveLogFile(name: String, write: suspend (BufferedWriter) -> Unit): String =
        writeLog(name, write = write) ?: AppContext.getString(R.string.log_save_failed)

    internal suspend fun writeLog(
        name: String,
        create: (String) -> UriFile = ::createOutput,
        open: (UriFile) -> OutputStream = { it.uri.outputStream() },
        write: suspend (BufferedWriter) -> Unit
    ): String? {
        // Module names can contain separators, including on file-based storage.
        val safeName = name.replace(Regex("""[/\\\x00-\x1F\x7F]"""), "_")
        return try {
            writeOutput(safeName, create) { file ->
                open(file).bufferedWriter().use { write(it) }
            }.toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            null
        }
    }

    fun Uri.inputStream() = cr.openInputStream(this) ?: throw FileNotFoundException()

    fun Uri.outputStream() = cr.openOutputStream(this, "rwt") ?: throw FileNotFoundException()

    internal fun String.sanitizeDisplayName(): String {
        val sb = StringBuilder()
        var count = 0
        var i = 0
        // Work on code points, so supplementary characters (e.g. invisible tag characters)
        // are recognized and never split
        while (i < length && count < MAX_DISPLAY_NAME_LENGTH) {
            val cp = codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (Character.isISOControl(cp) || type == Character.FORMAT.toInt() ||
                type == Character.SURROGATE.toInt() || type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt()) continue
            sb.appendCodePoint(cp)
            count++
        }
        return sb.toString().trim()
    }

    /**
     * Query the display name from the provider of an external URI. The provider is controlled
     * by another app, so never block on it indefinitely: give up after a timeout and cancel it.
     */
    private suspend fun queryDisplayName(uri: Uri): String? {
        val signal = CancellationSignal()
        // Not a child of the caller, so giving up doesn't have to wait for the provider
        val query = CoroutineScope(Dispatchers.IO).async {
            try {
                cr.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal
                )?.use { cursor ->
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not read the document label")
                null
            }
        }
        return try {
            withTimeoutOrNull(DISPLAY_NAME_QUERY_TIMEOUT_MS) { query.await() }
        } finally {
            if (!query.isCompleted) {
                signal.cancel()
                query.cancel()
            }
        }
    }

    suspend fun Uri.moduleLabel(): String {
        val provider = if (scheme == "content") authority?.sanitizeDisplayName() else null
        val label = if (provider.isNullOrEmpty()) null else queryDisplayName(this)?.sanitizeDisplayName()
        val name = label?.takeIf { it.isNotEmpty() }
            ?: lastPathSegment?.sanitizeDisplayName()?.takeIf { it.isNotEmpty() }
            ?: "module.zip"
        return if (provider.isNullOrEmpty()) name else "$name ($provider)"
    }

    interface UriFile {
        val uri: Uri
        fun delete(): Boolean
    }

    internal class LegacyUriFile(val file: File) : UriFile {
        override val uri get() = file.toUri()
        override fun delete() = file.delete()
        override fun toString() = file.toString()
    }

    @RequiresApi(api = 29)
    private class MediaStoreFile(private val id: Long, private val data: String) : UriFile {
        override val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
        override fun toString() = data
        override fun delete(): Boolean {
            val selection = "${MediaStore.MediaColumns._ID} == ?"
            val selectionArgs = arrayOf(id.toString())
            return cr.delete(uri, selection, selectionArgs) == 1
        }
    }
}
