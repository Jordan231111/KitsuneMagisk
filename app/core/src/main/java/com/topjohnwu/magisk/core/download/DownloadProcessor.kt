package com.topjohnwu.magisk.core.download

import android.net.Uri
import com.topjohnwu.magisk.StubApk
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.R
import com.topjohnwu.magisk.update.UpdateClient
import com.topjohnwu.magisk.update.UpdateFiles
import com.topjohnwu.magisk.core.repository.VerifiedUpdates
import com.topjohnwu.magisk.core.repository.selectedUpdateChannel
import com.topjohnwu.magisk.core.isRunningAsStub
import com.topjohnwu.magisk.core.ktx.copyAll
import com.topjohnwu.magisk.core.tasks.AppMigration
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.outputStream
import com.topjohnwu.magisk.utils.APKInstall
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal suspend fun copyManager(
    source: File, expectedSize: Long, revalidate: () -> Unit = {}, open: () -> OutputStream
) {
    runInterruptible {
        source.inputStream().use { input ->
            val copied = open().use { input.copyTo(it) }
            if (copied != expectedSize) throw IOException("Incomplete manager copy")
        }
        // A provider may block on the last write or close. Do not publish a
        // transfer from a superseded channel or expired release after it returns.
        revalidate()
    }
}

class DownloadProcessor(notifier: DownloadNotifier) : DownloadNotifier by notifier {

    suspend fun handle(stream: InputStream, subject: Subject) {
        when (subject) {
            is Subject.App -> {
                stream.close()
                throw IOException("App updates require authenticated metadata")
            }
            is Subject.Module -> {
                val saved = packageModule(stream, context.cacheDir, ::openInstaller,
                    create = { MediaStoreUtils.createOutput(subject.title) },
                    open = { it.uri.outputStream() },
                    discard = {
                        if (!it.delete()) throw IOException("Could not remove incomplete module download")
                    }
                )
                subject.file = saved.uri
            }
            else -> stream.use { input -> subject.file.outputStream().use { input.copyAll(it) } }
        }
    }

    suspend fun handleApp(subject: Subject.App, progress: UpdateClient.Progress) {
        val client = VerifiedUpdates.client(context)
        val metadata = client.accept(subject.json.signedMetadata, selectedUpdateChannel(client))
        val downloaded = File.createTempFile("verified-update-", ".apk", context.cacheDir)
        try {
            runInterruptible {
                client.download(metadata, downloaded, progress)
                if (metadata.channel != selectedUpdateChannel(client)) {
                    throw IOException("The selected update channel changed during download")
                }
            }
            fun revalidate() {
                client.accept(metadata.envelope, selectedUpdateChannel(client))
            }
            val saved = MediaStoreUtils.writeOutput("${subject.title}.apk") { file ->
                copyManager(downloaded, metadata.manager.size, ::revalidate) { file.uri.outputStream() }
            }
            subject.file = saved.uri
            currentCoroutineContext().ensureActive()
            if (isRunningAsStub) {
                val updateApk = StubApk.update(context)
                runInterruptible {
                    UpdateFiles.copyVerified(context, downloaded, updateApk, BuildConfig.APP_PACKAGE_NAME,
                        BuildConfig.APP_VERSION_CODE, metadata.fields["certificate_sha256"] as String)
                }
                try {
                    notifyUpdate(subject.notifyId) {
                        it.setProgress(0, 0, true)
                            .setContentTitle(context.getString(R.string.hide_app_title))
                            .setContentText("")
                    }
                    val stub = File.createTempFile("verified-stub-", ".apk", context.cacheDir)
                    try {
                        stub.writeBytes(UpdateFiles.asset(downloaded, "stub.apk", 8 * 1024 * 1024))
                        currentCoroutineContext().ensureActive()
                        revalidate()
                        subject.intent = AppMigration.upgradeStub(context, stub).userAction
                    } finally {
                        stub.delete()
                    }
                } catch (e: Exception) {
                    updateApk.delete()
                    throw e
                }
            } else {
                subject.intent = runInterruptible {
                    APKInstall.install(context, downloaded).userAction
                }
            }
        } finally {
            downloaded.delete()
        }
    }

    private fun openInstaller() = context.assets.open("module_installer.sh")

    suspend fun handleModule(src: InputStream, file: Uri) {
        // Instrumentation supplies and owns this destination.
        packageModule(src, context.cacheDir, ::openInstaller,
            create = { file }, open = { it.outputStream() }, discard = {})
    }
}

internal suspend fun <T : Any> packageModule(
    source: InputStream, cacheDir: File, installer: () -> InputStream,
    create: () -> T, open: (T) -> OutputStream, discard: (T) -> Unit
): T {
    var staged: File? = null
    var destination: T? = null
    try {
        // Transfers can overlap. Close the entire response before creating public output.
        val archive = source.use { input ->
            val file = File.createTempFile("module-", ".zip", cacheDir)
            staged = file
            file.outputStream().use { input.copyAll(it) }
            file
        }
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        val saved = ZipFile.Builder().setFile(archive).get().use { zin ->
            val file = create()
            destination = file
            ZipArchiveOutputStream(open(file)).use { zout ->
                for (dir in listOf("META-INF/", "META-INF/com/", "META-INF/com/google/", "META-INF/com/google/android/")) {
                    zout.putArchiveEntry(ZipArchiveEntry(dir))
                    zout.closeArchiveEntry()
                }
                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/android/update-binary"))
                installer().use { it.copyAll(zout) }
                zout.closeArchiveEntry()

                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/android/updater-script"))
                zout.write("#MAGISK\n".toByteArray())
                zout.closeArchiveEntry()

                zin.copyRawEntries(zout) { entry ->
                    coroutine.ensureActive()
                    !entry.name.startsWith("META-INF")
                }
            }
            file
        }
        coroutine.ensureActive()
        return saved
    } catch (failure: Throwable) {
        destination?.let { file ->
            runCatching { discard(file) }.onFailure { failure.addSuppressed(it) }
        }
        throw failure
    } finally {
        if (staged?.delete() == false) Timber.w("Could not remove module download cache")
    }
}
