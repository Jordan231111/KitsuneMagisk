package com.topjohnwu.magisk.core.utils

import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.provider.DocumentsContract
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

// Both callers stage beside the destination. Never delete the previous file
// or fall back to copying a partial result if an atomic rename fails.
internal fun File.publishReplacing(target: File) {
    if (File.separatorChar == '\\') {
        // The Windows JVM's File.renameTo cannot replace an existing reservation.
        Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } else if (!renameTo(target)) {
        // Keep checking the rename result on Android, including API 23–25.
        throw IOException("Cannot publish the completed file")
    }
}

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
    private fun insertFile(displayName: String, directory: String): MediaStoreFile {
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        values.put(MediaStore.MediaColumns.IS_PENDING, 1)

        // When a file with the same name exists and was not created by us:
        // - Before Android 11, insert will return null
        // - On Android 11+, the system will automatically create a new name
        // Thus the reason to restrict this method call to API 30+
        val fileUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Can't insert $displayName.")

        try {
            return readDownload(fileUri, pending = true)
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

    // Serialize MediaStore lookup and insertion, never the transfer itself.
    @RequiresApi(30)
    @Synchronized
    private fun createDownload(name: String, downloadDir: String): MediaStoreFile {
        val suffix = directorySuffix(downloadDir) ?: throw IOException("Invalid download directory")
        val directory = File(Environment.DIRECTORY_DOWNLOADS, suffix).path
        return reserveOutput(name) { candidate ->
            if (queryFile(candidate, directory) == null) insertFile(candidate, directory) else null
        }
    }

    // Unlike a normal failure, process death bypasses finally. Never stream
    // an incomplete image or archive under the filename a user would flash.
    internal fun stageOutput(name: String, downloadDir: String): PendingOutput {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
            return stageLocalOutput(downloadsDirectory(), name, downloadDir)
        val pending = createDownload(name, downloadDir)
        // A collision can change the final name. Only the row URI survives publication unchanged.
        val published = object : UriFile by pending {
            override fun toString() = uri.toString()
        }
        return PendingOutput(pending, lookup = { readDownload(pending.uri, pending = false) }) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (cr.update(pending.uri, values, null, null) != 1)
                throw IOException("Cannot publish the completed file")
            published
        }
    }

    // Only request a temporary grant to Android's local storage provider.
    // Write to a new child. Never truncate a supplied document or a previous image.
    internal fun stageDocument(name: String, tree: Uri): PendingOutput {
        validateOutputName(name)
        val path = tree.pathSegments
        if (tree.scheme != "content" || tree.authority != "com.android.externalstorage.documents" ||
            path.size != 2 || path[0] != "tree" || path[1].isBlank()
        ) throw IOException("Choose a local or mounted USB folder")
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val temporary = "kitsune-${UUID.randomUUID()}.partial"
        val created = DocumentsContract.createDocument(cr, parent, "application/octet-stream", temporary)
            ?: throw IOException("Cannot create a file in the selected folder")
        class Document(override val uri: Uri) : UriFile {
            override fun delete() = DocumentsContract.deleteDocument(cr, uri)
            override fun toString() = DocumentsContract.getDocumentId(uri)
        }
        return PendingOutput(Document(created)) {
            val published = DocumentsContract.renameDocument(cr, created, name)
                ?: throw IOException("Cannot rename the verified image")
            Document(published)
        }
    }

    internal fun stageLocalOutput(downloads: File, name: String, downloadDir: String): PendingOutput {
        // A valid module filename may already use the entire filesystem name limit.
        validateOutputName(name)
        val pending = createLocalOutput(downloads, ".kitsune.partial", downloadDir)
        return PendingOutput(pending) {
            val target = createLocalOutput(downloads, name, downloadDir)
            try {
                pending.file.publishReplacing(target.file)
            } catch (failure: Throwable) {
                runCatching {
                    if (!target.delete()) throw IOException("Cannot remove the empty file reservation")
                }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
            target
        }
    }

    internal class PendingOutput(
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
                Timber.w(e, "Could not read the published file path")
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
        // Some filesystems resolve a link only when the full path exists.
        // Check the existing ancestor before mkdirs can follow it out of Download.
        var existing = parent.absoluteFile
        while (!existing.exists()) {
            existing = existing.parentFile ?: throw IOException("Storage unavailable")
        }
        val resolved = existing.canonicalFile.resolve(parent.absoluteFile.relativeTo(existing))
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

    private fun validateOutputName(name: String) {
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name)
            throw IOException("Invalid output filename")
    }

    private inline fun <T : UriFile> reserveOutput(name: String, reserve: (String) -> T?): T {
        validateOutputName(name)
        val stem = name.substringBeforeLast('.')
        val extension = name.removePrefix(stem)
        val encoded = stem.toByteArray()
        val budget = MAX_COMPONENT_BYTES - extension.toByteArray().size
        for (i in 0..999) {
            val suffix = if (i == 0) "" else " ($i)"
            // The suffix is ASCII. Reserve its bytes and never split a UTF-8 code point.
            var end = budget - suffix.length
            val prefix = if (end >= encoded.size) stem else {
                while (end > 0 && (encoded[end].toInt() and 0xc0) == 0x80) end--
                if (end <= 0) throw IOException("Output filename extension is too long")
                encoded.decodeToString(endIndex = end)
            }
            val candidate = "$prefix$suffix$extension"
            reserve(candidate)?.let { return it }
        }
        throw IOException("No unused output filename available")
    }

    private fun stageDownload(name: String) = stageOutput(name, Config.downloadDir)

    // Only publish when the writer has closed its streams and verified the result.
    // A killed process can leave a pending row or partial file, never a partial APK or ZIP.
    internal suspend fun writeOutput(
        name: String,
        stage: (String) -> PendingOutput = ::stageDownload,
        write: suspend (UriFile) -> Unit
    ): UriFile {
        currentCoroutineContext().ensureActive()
        val pending = stage(name)
        try {
            currentCoroutineContext().ensureActive()
            write(pending.staging)
            currentCoroutineContext().ensureActive()
            return pending.publish()
        } catch (failure: Throwable) {
            runCatching {
                if (!pending.discard()) throw IOException("Could not remove incomplete output")
            }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    suspend fun saveLogFile(name: String, write: suspend (BufferedWriter) -> Unit): String =
        writeLog(name, write = write) ?: AppContext.getString(R.string.log_save_failed)

    internal suspend fun writeLog(
        name: String,
        stage: (String) -> PendingOutput = ::stageDownload,
        open: (UriFile) -> OutputStream = { it.uri.outputStream() },
        write: suspend (BufferedWriter) -> Unit
    ): String? {
        // Module names can contain separators, including on file-based storage.
        val safeName = name.replace(Regex("""[/\\\x00-\x1F\x7F]"""), "_")
        return try {
            writeOutput(safeName, stage) { file ->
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
        if (provider.isNullOrEmpty()) return name
        // Keep third-party authorities visible. Only system providers may
        // substitute a localized label for their package identifier.
        val source = withContext(Dispatchers.IO) {
            try {
                val pm = AppContext.packageManager
                pm.resolveContentProvider(provider, 0)
                    ?.takeIf { it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                    ?.loadLabel(pm)?.toString()?.sanitizeDisplayName()?.takeIf { it.isNotBlank() }
            } catch (_: SecurityException) {
                null
            }
        }
        return "$name (${source ?: provider})"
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
