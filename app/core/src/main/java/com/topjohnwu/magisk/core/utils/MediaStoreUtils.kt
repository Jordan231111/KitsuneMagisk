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

    private fun relativePath(name: String) =
        if (name.isEmpty()) Environment.DIRECTORY_DOWNLOADS
        else Environment.DIRECTORY_DOWNLOADS + File.separator + name

    fun fullPath(name: String): String =
        File(Environment.getExternalStorageDirectory(), relativePath(name)).canonicalPath

    private val downloadPath get() = relativePath(Config.downloadDir)

    @RequiresApi(api = 30)
    @Throws(IOException::class)
    private fun insertFile(displayName: String): MediaStoreFile {
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, downloadPath)
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)

        // When a file with the same name exists and was not created by us:
        // - Before Android 11, insert will return null
        // - On Android 11+, the system will automatically create a new name
        // Thus the reason to restrict this method call to API 30+
        val fileUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Can't insert $displayName.")

        try {
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA)
            cr.query(fileUri, projection, null, null, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(idIndex)
                    val data = cursor.getString(dataColumn)
                    return MediaStoreFile(id, data)
                }
            }
            throw IOException("Can't query $displayName.")
        } catch (failure: Throwable) {
            // The caller cannot remove an unfinished row until it receives a UriFile.
            runCatching {
                if (cr.delete(fileUri, null, null) != 1) throw IOException("Could not remove empty download")
            }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    @RequiresApi(api = 29)
    private fun queryFile(displayName: String): UriFile? {
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA)
        // Before Android 10, we wrote the DISPLAY_NAME field when insert, so it can be used.
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} == ?"
        val selectionArgs = arrayOf(displayName)
        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        val query = cr.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection, selection, selectionArgs, sortOrder)
        query?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val data = cursor.getString(dataColumn)
                if (data.endsWith(downloadPath + File.separator + displayName)) {
                    return MediaStoreFile(id, data)
                }
            }
        }
        return null
    }

    @Throws(IOException::class)
    fun getFile(displayName: String): UriFile {
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Fallback to file based I/O pre Android 11
            val parent = File(Environment.getExternalStorageDirectory(), downloadPath)
            parent.mkdirs()
            LegacyUriFile(File(parent, displayName))
        } else {
            queryFile(displayName) ?: insertFile(displayName)
        }
    }

    // A failed patch may delete its own output. Never reuse an existing file,
    // including an input already named magisk_patched.img in Downloads.
    fun createOutput(name: String): UriFile {
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.')
        for (i in 0..999) {
            val candidate = if (i == 0) name else "$stem ($i).$extension"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (queryFile(candidate) == null) return insertFile(candidate)
            } else {
                val parent = File(Environment.getExternalStorageDirectory(), downloadPath)
                parent.mkdirs()
                val file = File(parent, candidate)
                if (file.createNewFile()) return LegacyUriFile(file)
            }
        }
        throw IOException("No unused output filename available")
    }

    suspend fun saveLogFile(name: String, write: suspend (BufferedWriter) -> Unit): String =
        writeLog(name, { safeName ->
            val file = getFile(safeName)
            file.toString() to file.uri.outputStream()
        }, write) ?: AppContext.getString(R.string.log_save_failed)

    internal suspend fun writeLog(
        name: String,
        open: (String) -> Pair<String, OutputStream>,
        write: suspend (BufferedWriter) -> Unit
    ): String? {
        // Module names can contain separators, including on file-based storage.
        val safeName = name.replace(Regex("""[/\\\x00-\x1F\x7F]"""), "_")
        return try {
            val (path, output) = open(safeName)
            output.bufferedWriter().use { write(it) }
            path
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            null
        }
    }

    fun Uri.inputStream() = cr.openInputStream(this) ?: throw FileNotFoundException()

    fun Uri.outputStream() = cr.openOutputStream(this, "rwt") ?: throw FileNotFoundException()

    fun Uri.openFd() = cr.openFileDescriptor(this, "r") ?: throw FileNotFoundException()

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

    private class LegacyUriFile(private val file: File) : UriFile {
        override val uri = file.toUri()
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
