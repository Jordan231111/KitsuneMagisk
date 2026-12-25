package com.topjohnwu.magisk.core.tasks

import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import androidx.core.os.postDelayed
import com.topjohnwu.magisk.StubApk
import com.topjohnwu.magisk.core.AppApkPath
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.di.ServiceLocator
import com.topjohnwu.magisk.core.isRunningAsStub
import com.topjohnwu.magisk.core.ktx.copyAll
import com.topjohnwu.magisk.core.ktx.writeTo
import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.magisk.core.utils.DummyList
import com.topjohnwu.magisk.core.utils.MediaStoreUtils
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.inputStream
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.outputStream
import com.topjohnwu.magisk.core.utils.ProgressInputStream
import com.topjohnwu.magisk.core.utils.ProgressOutputStream
import com.topjohnwu.magisk.core.utils.TransferMeter
import com.topjohnwu.magisk.core.utils.RootUtils
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import com.topjohnwu.superuser.internal.UiThreadHandler
import com.topjohnwu.superuser.nio.ExtendedFile
import com.topjohnwu.superuser.nio.FileSystemManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

private const val PATCH_BUFFER_SIZE = 1024 * 1024

// The reading coroutine cannot run a completion callback while blocked in I/O.
// Arm a child before the first read, and dispatch cancellation away from the UI.
internal suspend fun <T> withInputCancellation(cancelInput: () -> Unit, read: suspend () -> T): T =
    coroutineScope {
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!this@coroutineScope.isActive) cancelInput()
            }
        }
        try {
            ensureActive()
            read()
        } catch (e: Exception) {
            // A cancelled HTTP call or provider can report an I/O error.
            ensureActive()
            throw e
        } finally {
            watcher.cancel()
        }
    }

// A provider pipe can stay open without sending another byte. Poll in short
// intervals without imposing an overall deadline on a legitimate large file.
internal suspend fun copyProviderInput(input: InputStream, output: OutputStream, ready: (Int) -> Boolean) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(PATCH_BUFFER_SIZE)
    while (true) {
        context.ensureActive()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Image read interrupted")
        if (!ready(200)) continue
        context.ensureActive()
        val n = input.read(buffer)
        if (n < 0) return
        if (n == 0) throw IOException("Document provider returned no data")
        output.write(buffer, 0, n)
    }
}

object SystemModeConsent {
    private const val TTL_MILLIS = 5 * 60 * 1000L
    private const val TOKEN_BYTES = 32
    private val hex = "0123456789abcdef".toCharArray()
    private val random = SecureRandom()
    private var token: String? = null
    private var expiresAt = 0L

    @Synchronized
    fun issue(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val encoded = CharArray(bytes.size * 2)
        bytes.forEachIndexed { index, byte ->
            val value = byte.toInt() and 0xff
            encoded[index * 2] = hex[value ushr 4]
            encoded[index * 2 + 1] = hex[value and 0x0f]
        }
        return encoded.concatToString().also {
            token = it
            expiresAt = SystemClock.elapsedRealtime() + TTL_MILLIS
        }
    }

    @Synchronized
    internal fun consume(candidate: String?): Boolean {
        val issued = token ?: return false
        if (SystemClock.elapsedRealtime() >= expiresAt) {
            clear()
            return false
        }
        if (candidate == null)
            return false
        val valid = MessageDigest.isEqual(
            issued.toByteArray(StandardCharsets.US_ASCII),
            candidate.toByteArray(StandardCharsets.US_ASCII),
        )
        if (valid)
            clear()
        return valid
    }

    private fun clear() {
        token = null
        expiresAt = 0L
    }
}

abstract class MagiskInstallImpl protected constructor(
    protected val console: MutableList<String>,
    private val logs: MutableList<String>
) {

    private lateinit var installDir: ExtendedFile
    private lateinit var srcBoot: ExtendedFile
    private var isolatedPatch = false
    protected var systemModeOperation = false
        private set

    private val shell = Shell.getShell()
    private val useRootDir = shell.isRoot && Info.noDataExec
    protected val context get() = ServiceLocator.deContext

    private val rootFS get() = RootUtils.fs
    private val localFS get() = FileSystemManager.getLocal()

    protected open val outputDirectory: String get() = Config.downloadDir
    protected open val inputControl: FileInputControl? get() = null

    private val destName: String by lazy {
        if (Config.randName) {
            val alpha = "abcdefghijklmnopqrstuvwxyz"
            val alphaNum = "$alpha${alpha.uppercase(Locale.ROOT)}0123456789"
            val random = SecureRandom()
            StringBuilder("magisk_patched-${BuildConfig.APP_VERSION_CODE}_").run {
                for (i in 1..5) {
                    append(alphaNum[random.nextInt(alphaNum.length)])
                }
                toString()
            }
        } else {
            "magisk_patched"
        }
    }

    private fun findImage(slot: String, inactive: Boolean = false): Boolean {
        val option = if (inactive) " --inactive" else ""
        val cmd =
            "RECOVERYMODE=${Config.recovery} " +
            "VENDORBOOT=${Info.isVendorBoot} " +
            "SLOT=$slot " +
            "find_boot_image$option; echo \$BOOTIMAGE"
        val bootPath = ("($cmd)").fsh()
        if (bootPath.isEmpty()) {
            console.add("! Unable to detect target image")
            return false
        }
        srcBoot = rootFS.getFile(bootPath)
        console.add("- Target image: $bootPath")
        return true
    }

    private fun findImage(): Boolean {
        return findImage(Info.slot)
    }

    private suspend fun extractFiles(systemMode: Boolean = false, filePatch: Boolean = false): Boolean {
        console.add("- Device platform: ${Const.CPU_ABI}")
        console.add("- Installing: ${BuildConfig.APP_VERSION_NAME} (${BuildConfig.APP_VERSION_CODE})")

        // The daemon consumes "install" at boot. Preserve an update that was
        // already queued. Only use the inbox for a file patch if this operation
        // created it exclusively and no managed transaction owns the runtime.
        val parent = context.filesDir.parent
        val inbox = localFS.getFile(parent, "install")
        if (filePatch) {
            isolatedPatch = Info.isSystemMode || systemModeNeedsManagedPath() ||
                (useRootDir && rootFS.getFile(Const.TMPDIR).exists()) || !inbox.mkdir()
        }
        installDir = when {
            isolatedPatch -> localFS.getFile(parent, Const.PATCH_INSTALL_DIR)
            systemMode -> localFS.getFile(parent, Const.SYSTEM_MODE_INSTALL_DIR)
            else -> inbox
        }
        if (!filePatch || isolatedPatch) {
            installDir.deleteRecursively()
            if (!installDir.mkdirs()) {
                console.add("! Cannot prepare the installer working directory")
                return false
            }
        }

        try {
            // Extract binaries
            if (isRunningAsStub) {
                // This is the verified manager APK, not a firmware archive.
                // Commons Compress converts DOS timestamps to FileTime while
                // reading its directory, which fails on API 23–25.
                ZipFile(StubApk.current(context)).use { zf ->
                    zf.entries().asSequence().filter {
                        !it.isDirectory && it.name.startsWith("lib/${Const.CPU_ABI}/")
                    }.forEach {
                        val n = it.name.substring(it.name.lastIndexOf('/') + 1)
                        val name = n.substring(3, n.length - 3)
                        val dest = File(installDir, name)
                        zf.getInputStream(it).writeTo(dest)
                        dest.setExecutable(true)
                    }

                    val abi32 = Const.CPU_ABI_32
                    if (Process.is64Bit() && abi32 != null) {
                        val entry = zf.getEntry("lib/$abi32/libmagisk.so")
                        if (entry != null) {
                            val magisk32 = File(installDir, "magisk32")
                            zf.getInputStream(entry).writeTo(magisk32)
                        }
                    }
                }
            } else {
                val info = context.applicationInfo
                val libs = File(info.nativeLibraryDir).listFiles { _, name ->
                    name.startsWith("lib") && name.endsWith(".so")
                } ?: emptyArray()

                for (lib in libs) {
                    val name = lib.name.substring(3, lib.name.length - 3)
                    Os.symlink(lib.path, "$installDir/$name")
                }

                // Also extract magisk32 on 64-bit devices that supports 32-bit
                val abi32 = Const.CPU_ABI_32
                if (Process.is64Bit() && abi32 != null) {
                    val name = "lib/$abi32/libmagisk.so"
                    val entry = javaClass.classLoader!!.getResourceAsStream(name)
                    if (entry != null) {
                        val magisk32 = File(installDir, "magisk32")
                        entry.writeTo(magisk32)
                    }
                }
            }

            // Extract scripts
            for (script in installScripts) {
                val dest = File(installDir, script)
                context.assets.open(script).writeTo(dest)
            }
            // Extract chromeos tools
            File(installDir, "chromeos").mkdir()
            for (file in listOf("futility", "kernel_data_key.vbprivk", "kernel.keyblock")) {
                val name = "chromeos/$file"
                val dest = File(installDir, name)
                context.assets.open(name).writeTo(dest)
            }
        } catch (e: Exception) {
            console.add("! Unable to extract files")
            Timber.e(e)
            return false
        }

        if (useRootDir) {
            // Move everything to tmpfs to workaround Samsung bullshit
            rootFS.getFile(if (isolatedPatch) Const.PATCH_TMPDIR else Const.TMPDIR).also {
                val copied = ("rm -rf \"$it\" && mkdir -p \"$it\" && " +
                    "cp_readlink \"$installDir\" \"$it\" && rm -rf \"$installDir\"").sh()
                if (!copied.isSuccess) {
                    console.add("! Failed to prepare the installer working directory")
                    return false
                }
                installDir = it
            }
        }

        return true
    }

    private suspend fun processFile(uri: Uri): Boolean {
        val previousVbmeta = Info.patchBootVbmeta
        try {
            return when (uri.scheme?.lowercase(Locale.ROOT)) {
                "https", "http" -> {
                    val requests = DataChannel.Http.Requests()
                    withInputCancellation(requests::cancel) {
                        DataChannel.Http(ServiceLocator.okhttp, uri.toString(), requests).use { processInput(it) }
                    }
                }
                "file", "content" -> {
                    val signal = CancellationSignal()
                    withInputCancellation(signal::cancel) {
                        val fd = context.contentResolver.openFileDescriptor(uri, "r", signal)
                            ?: throw FileNotFoundException("Cannot open input")
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                            currentCoroutineContext().ensureActive()
                            // Keep regular files seekable in place.
                            if (OsConstants.S_ISREG(Os.fstat(stream.fd).st_mode) && stream.channel.size() > 0) {
                                DataChannel.File(stream.channel).use { processInput(it) }
                            } else {
                                val poll = arrayOf(StructPollfd().apply {
                                    this.fd = stream.fd
                                    events = OsConstants.POLLIN.toShort()
                                })
                                val cache = File.createTempFile("patch-", ".tmp", context.cacheDir)
                                try {
                                    console.add("- Copying provider input to cache")
                                    withProgress(0L) { staging ->
                                        staging.input(stream).use { source ->
                                            staging.output(cache.outputStream()).use { output ->
                                                // A hangup may still have buffered bytes. Read through EOF
                                                // so AutoCloseInputStream also checks reliable pipe errors.
                                                copyProviderInput(source, output) { timeout -> Os.poll(poll, timeout) > 0 }
                                            }
                                        }
                                    }
                                    currentCoroutineContext().ensureActive()
                                    cache.inputStream().use { input ->
                                        DataChannel.File(input.channel).use { processInput(it) }
                                    }
                                } finally {
                                    if (!cache.delete()) Timber.w("Could not remove cached patch input")
                                }
                            }
                        }
                    }
                }
                else -> throw IOException("Unsupported input URI")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            console.add(when (e) {
                is TarProcessor.NoBootException -> "! No boot image found"
                is SecurityException -> "! Permission denied while opening input or output"
                is IOException -> "! ${e.message ?: "Image processing failed"}"
                else -> "! Invalid image or storage error"
            })
            return false
        } finally {
            Info.patchBootVbmeta = previousVbmeta
        }
    }

    private suspend inline fun <T> withProgress(total: Long, block: (TransferProgress) -> T): T {
        val progress = TransferProgress(total, console, CoroutineScope(currentCoroutineContext()))
        return try {
            block(progress)
        } finally {
            progress.stopRefresh()
        }
    }

    internal class TransferProgress(
        private var total: Long,
        private val console: MutableList<String>,
        private val scope: CoroutineScope,
        private val clock: () -> Long = SystemClock::elapsedRealtime,
        private val waitFor: suspend (Long) -> Unit = { delay(it) }
    ) {
        private val read = TransferMeter(clock())
        private var write = TransferMeter(clock())
        private var refresh: Job? = null
        private var expiresAt = Long.MAX_VALUE

        private fun TransferMeter.describe(now: Long) =
            "%.2f MiB · %.2f MiB/s".format(bytes / 1048576.0, rate(now))

        private fun display(now: Long) {
            expiresAt = minOf(read.expiresAt(now), write.expiresAt(now))
            val percent = if (total > 0) " (%.1f%%)".format(100.0 * read.bytes / total) else ""
            console.add("\rRead : ${read.describe(now)}$percent\nWrite: ${write.describe(now)}")
        }

        @Synchronized
        private fun update(meter: TransferMeter, bytes: Long, partitionBytes: Long? = null) {
            val now = clock()
            if (!scope.isActive || !meter.update(bytes, now)) return
            if (partitionBytes != null) total = partitionBytes
            display(now)
            // A blocked read or write has no callback. Wake only for the next
            // displayed rate's expiry, sharing one timer across both directions.
            if (refresh != null || expiresAt == Long.MAX_VALUE) return
            refresh = scope.launch {
                while (isActive) {
                    val remaining = synchronized(this@TransferProgress) {
                        if (!isActive) return@launch
                        val current = clock()
                        if (current >= expiresAt) display(current)
                        if (expiresAt == Long.MAX_VALUE) {
                            refresh = null
                            return@launch
                        }
                        expiresAt - current
                    }
                    waitFor(remaining)
                }
            }
        }

        @Synchronized
        fun stopRefresh() {
            refresh?.cancel()
            refresh = null
        }

        fun payloadRead(bytes: Long, partitionBytes: Long) = update(read, bytes, partitionBytes)

        fun bytesWritten(bytes: Long) = update(write, bytes)

        fun input(stream: InputStream) = ProgressInputStream(stream) { update(read, it) }

        @Synchronized
        fun output(stream: OutputStream): ProgressOutputStream {
            write = TransferMeter(clock())
            return ProgressOutputStream(stream) { update(write, it) }
        }
    }

    private suspend fun processInput(input: DataChannel): Boolean =
        PatchFileClassifier(input).use { file ->
            logs.add("Input type: ${file.type}, payload: ${file.entryPath ?: "<input>"}")
            val control = inputControl
            if (file.type == PatchFileClassifier.Type.RecoveryGpt && control?.interactiveRecovery == true) {
                processRecovery(control) { input.slice(0, input.size()) }
            } else {
                processImage(file)
            }
        }

    private suspend fun processImage(file: PatchFileClassifier): Boolean =
        withProgress(file.rawSize) { progress ->
            when (file.type) {
                PatchFileClassifier.Type.Tar -> writeOutput("tar", progress) { out ->
                    val tar = TarProcessor(installDir, out, console, logs)
                    srcBoot = file.openStream(progress::input).use { tar.start(it) }
                    progress.stopRefresh()
                    currentCoroutineContext().ensureActive()
                    inputControl?.beforePatch()
                    if (!patchBoot()) return@writeOutput false
                    currentCoroutineContext().ensureActive()
                    tar.finish(patchedImage())
                    true
                }
                PatchFileClassifier.Type.RecoveryGpt -> {
                    console.add("- Checking recovery image (read only)")
                    val parts = file.openStream(progress::input).use {
                        RecoveryGptProcessor(it, file.size).inspect()
                    }
                    logs.add("Verified both Aluminium recovery tables and ${parts.size} partition extents")
                    throw IOException("Partition tables validated. Interactive review required. No output was written.")
                }
                else -> {
                    srcBoot = installDir.getChildFile("boot.img")
                    if (file.type == PatchFileClassifier.Type.PayloadBin) {
                        console.add("- Processing as OTA package")
                        file.otaMetadata()?.let { metadata ->
                            logs.add(metadata)
                            metadata.lineSequence().filter { it.startsWith("post-") }.forEach {
                                console.add("  ${it.substringAfter('-')}")
                            }
                        }
                        OtaPayloadExtractor(srcBoot, console, logs, progress::payloadRead)
                            .extract(file.openChannel())
                    } else {
                        console.add(file.entryPath?.let { "- Extracting: $it (${file.size} bytes)" }
                            ?: "- Copying image to cache")
                        file.openStream(progress::input).use { src ->
                            val copied = srcBoot.newOutputStream().use { src.copyAll(it, PATCH_BUFFER_SIZE) }
                            if (copied != file.size) throw IOException("Unexpected end of image")
                        }
                    }
                    progress.stopRefresh()
                    currentCoroutineContext().ensureActive()
                    inputControl?.beforePatch()
                    if (!patchBoot()) return false
                    currentCoroutineContext().ensureActive()
                    writeOutput("img", progress) { out ->
                        val patched = patchedImage()
                        val written = patched.newInputStream().use { it.copyAll(out, PATCH_BUFFER_SIZE) }
                        if (written <= 0 || written != patched.length()) throw IOException("Short image write")
                        true
                    }
                }
            }
        }

    private suspend fun processRecovery(control: FileInputControl, source: () -> DataChannel): Boolean {
        // The installer lock owns this workspace. Reclaim a partial disk after process death.
        val work = File(context.cacheDir, "recovery-work")
        if ((work.exists() && !work.deleteRecursively()) || !work.mkdir()) {
            throw IOException("Cannot prepare recovery workspace")
        }
        isolatedPatch = true
        try {
            console.add("- Checking recovery image (read only)")
            val prepared = withProgress(0) { progress ->
                RecoveryGptProcessor.prepareArchiveIn(work, source, onProgress = progress::payloadRead)
            }
            prepared.use { disk ->
                logs.add("Verified both recovery partition tables and source SHA-256 ${disk.sha256}")
                val part = disk.initPartition
                RecoveryGptProcessor.checkInitBoot(disk.initBoot, part.length)
                // Raw USB erasure still needs physical qualification. Mounted
                // folders use Android's document provider in both variants.
                val device = if (BuildConfig.DEBUG) RecoveryDrive.candidates(context).singleOrNull() else null
                val choice = control.chooseOutput(RecoveryUsbSession.Image(disk.size, disk.sha256), device != null)
                currentCoroutineContext().ensureActive()
                srcBoot = installDir.getChildFile("boot.img")
                disk.initBoot.inputStream().use { input ->
                    srcBoot.newOutputStream().use { out ->
                        if (input.copyAll(out, PATCH_BUFFER_SIZE) != part.length) throw IOException("Short init_boot read")
                    }
                }
                currentCoroutineContext().ensureActive()
                console.add("- Patching init_boot_a only. Vendor recovery and verification policy are unchanged.")
                if (!patchBoot(recoveryDisk = true)) return false
                currentCoroutineContext().ensureActive()
                val patched = File(work, "patched.img")
                patchedImage().newInputStream().use { input ->
                    patched.outputStream().use { out -> input.copyAll(out, PATCH_BUFFER_SIZE) }
                }
                RecoveryGptProcessor.checkInitBoot(patched, part.length)
                console.add("- Rebuilding recovery image")
                when (choice) {
                    FileInputControl.Output.Download -> return saveRecovery(control, disk, patched, source, null)
                    is FileInputControl.Output.Folder -> return saveRecovery(control, disk, patched, source, choice.uri)
                    FileInputControl.Output.ReviewDrive -> Unit
                    FileInputControl.Output.Erase -> throw IOException("Unexpected USB confirmation")
                }
                val staged = withProgress(disk.size) { progress ->
                    RecoveryGptProcessor.stageArchiveIn(work, disk, mapOf(part to patched), source, progress::payloadRead)
                }
                return staged.use {
                    console.add("- Requesting USB access for review")
                    RecoveryDrive.open(context, checkNotNull(device)).use { drive -> writeDrive(control, drive, it) }
                }
            }
        } finally {
            if (!work.deleteRecursively()) console.add("! Could not remove temporary recovery files")
        }
    }

    private suspend fun saveRecovery(
        control: FileInputControl, disk: RecoveryGptProcessor.Prepared,
        patched: File, source: () -> DataChannel, folder: Uri?
    ): Boolean = withProgress(disk.size) { progress ->
        lateinit var image: RecoveryUsbSession.Image
        writeOutput("bin", progress, folder = folder, verify = { uri ->
            console.add("- Verifying saved image")
            withProgress(image.size) { read ->
                uri.inputStream().use { input ->
                    RecoveryGptProcessor.verifyOutput(image, input, read::payloadRead)
                }
            }
            console.add("- Output SHA-256 ${image.sha256}")
            control.beforePatch()
        }) { out ->
            image = RecoveryGptProcessor.writePatchedArchive(disk, patched, source, out, progress::payloadRead)
            true
        }
    }

    private suspend fun writeDrive(
        control: FileInputControl, drive: RecoveryDrive, disk: RecoveryGptProcessor.Staged
    ): Boolean {
        val review = drive.review(disk) ?: throw IOException("Unsupported or insufficient USB drive")
        control.confirmErase(review)
        control.beforePatch()
        currentCoroutineContext().ensureActive()
        console.add("- Keep USB connected until verification finishes")
        val verified = withProgress(disk.image.size) { progress ->
            var previous: RecoveryUsbSession.State? = null
            drive.confirmAndWrite(review, disk) { phase, offset, size ->
                if (phase != previous) {
                    previous = phase
                    console.add("- USB $phase")
                }
                if (phase == RecoveryUsbSession.State.WRITING) progress.bytesWritten(offset)
                else progress.payloadRead(offset, size)
            }
        }
        if (!verified) throw IOException("USB output failed (${drive.state}). Do not use this media.")
        console.add("- Verified USB readback SHA-256 ${disk.image.sha256}")
        return true
    }

    private suspend fun writeOutput(
        extension: String,
        progress: TransferProgress,
        folder: Uri? = null,
        verify: (suspend (Uri) -> Unit)? = null,
        write: suspend (OutputStream) -> Boolean
    ): Boolean {
        val name = "$destName.$extension"
        val pending = if (folder == null) MediaStoreUtils.stageOutput(name, outputDirectory)
            else MediaStoreUtils.stageDocument(name, folder)
        val file: MediaStoreUtils.UriFile
        try {
            progress.output(pending.staging.uri.outputStream().buffered(PATCH_BUFFER_SIZE)).use {
                if (!write(it)) return false
            }
            progress.stopRefresh()
            currentCoroutineContext().ensureActive()
            verify?.invoke(pending.staging.uri)
            currentCoroutineContext().ensureActive()
            file = pending.publish()
            inputControl?.outputName = file.toString().substringAfterLast('/')
        } finally {
            if (!runCatching { pending.discard() }.getOrDefault(false)) {
                console.add("! Could not remove incomplete output: ${pending.staging}")
            }
        }
        console.add("")
        console.add("****************************")
        console.add(" Output file is written to ")
        console.add(" $file ")
        console.add("****************************")
        patchOutput().delete()
        srcBoot.delete()
        if (!isolatedPatch) "cp_readlink $installDir".sh()
        return true
    }

    // The repacker publishes a new inode by rename. On older Android releases
    // a root-created inode can lack the manager's app-data categories, even
    // in a local working directory. Use the writer's filesystem for that one
    // private result. No permission, ownership or SELinux changes are needed.
    private fun patchOutput(): ExtendedFile {
        val directory = if (shell.isRoot) rootFS.getFile(installDir.path) else installDir
        return directory.getChildFile("new-boot.img")
    }

    private fun patchedImage(): ExtendedFile {
        val image = patchOutput()
        if (image.isSymlink || !image.isFile || image.length() <= 0)
            throw IOException("Invalid boot patch result")
        return image
    }

    private fun patchBoot(direct: Boolean = false, recoveryDisk: Boolean = false): Boolean {
        val newBoot = installDir.getChildFile("new-boot.img")
        if (!useRootDir) {
            // Create output files before hand
            newBoot.createNewFile()
            File(installDir, "stock_boot.img").createNewFile()
        }

        val cmds = arrayOf(
            "cd $installDir",
            "KEEPFORCEENCRYPT=${recoveryDisk || Config.keepEnc} " +
            "KEEPVERITY=${recoveryDisk || Config.keepVerity} " +
            "PATCHVBMETAFLAG=${!recoveryDisk && Info.patchBootVbmeta} " +
            "RECOVERYMODE=${!recoveryDisk && Config.recovery} " +
            "LEGACYSAR=${!recoveryDisk && Info.legacySAR} " +
                "sh boot_patch.sh $srcBoot" + if (direct) " --direct" else "")
        val isSuccess = cmds.sh().isSuccess

        shell.newJob().add("./magiskboot cleanup", "cd /").exec()

        return isSuccess
    }

    private fun flashBoot() = "direct_install $installDir $srcBoot".sh().isSuccess

    private fun postOTA(slot: String): Boolean {
        if (!"post_ota $slot".sh().isSuccess) {
            console.add("! Could not activate the patched OTA slot")
            return false
        }

        console.add("*************************************************************")
        console.add(" Boot control selected slot $slot for the next reboot")
        console.add(" Go back to System Updates and press Restart to complete OTA")
        console.add("*************************************************************")
        return true
    }

    private fun Array<String>.eq() = shell.newJob().add(*this).to(console, logs).enqueue()
    private fun String.sh() = shell.newJob().add(this).to(console, logs).exec()
    private fun Array<String>.sh() = shell.newJob().add(*this).to(console, logs).exec()
    private fun String.fsh() = ShellUtils.fastCmd(shell, this)
    private fun Array<String>.fsh() = ShellUtils.fastCmd(shell, *this)

    private fun systemModeTransactionPresent() =
        (
            "[ -e /data/adb/kitsune/system-mode/transaction.env ] || " +
                "[ -L /data/adb/kitsune/system-mode/transaction.env ]"
        ).sh().isSuccess

    private fun systemModeTerminalMarkerPresent() =
        (
            "[ -e /data/adb/.kitsune-system-mode-setup-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-setup-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-setup-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-setup-v1.env.new ] || " +
                "[ -e /data/adb/.kitsune-system-mode-rollback-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-rollback-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-rollback-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-rollback-v1.env.new ] || " +
                "[ -e /data/adb/.kitsune-system-mode-prior-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-prior-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-prior-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-prior-v1.env.new ]"
        ).sh().isSuccess

    private fun systemModeStateStoragePresent() =
        (
            "[ -e /data/adb/.kitsune-system-mode-setup-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-setup-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-setup-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-setup-v1.env.new ] || " +
                "[ -e /data/adb/.kitsune-system-mode-rollback-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-rollback-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-rollback-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-rollback-v1.env.new ] || " +
                "[ -e /data/adb/.kitsune-system-mode-prior-v1.env ] || " +
                "[ -L /data/adb/.kitsune-system-mode-prior-v1.env ] || " +
                "[ -e /data/adb/.kitsune-system-mode-prior-v1.env.new ] || " +
                "[ -L /data/adb/.kitsune-system-mode-prior-v1.env.new ] || " +
                "[ -L /data/adb/kitsune/system-mode ] || " +
                "{ [ -e /data/adb/kitsune/system-mode ] && " +
                "[ ! -d /data/adb/kitsune/system-mode ]; } || " +
                "[ -L /data/adb/kitsune/system-mode/rollback ] || " +
                "{ [ -e /data/adb/kitsune/system-mode/rollback ] && " +
                "[ ! -d /data/adb/kitsune/system-mode/rollback ]; } || " +
                "find /data/adb/kitsune/system-mode -mindepth 1 -maxdepth 1 " +
                "! -name rollback -print -quit 2>/dev/null | grep -q . || " +
                "find /data/adb/kitsune/system-mode/rollback -mindepth 1 " +
                "-print -quit 2>/dev/null | grep -q ."
        ).sh().isSuccess

    private fun systemModeState() =
        (
            "awk 'index(\$0, \"STATE=\") == 1 { count++; value=substr(\$0, 7) } " +
                "END { if (count == 1) print value; else exit 1 }' " +
                "/data/adb/kitsune/system-mode/transaction.env 2>/dev/null"
        ).fsh()

    private fun hasSystemModeFootprint(): Boolean {
        val command =
            "grep -qx 'SYSTEMMODE=true' /system/etc/init/magisk/config 2>/dev/null || " +
                "grep -qx 'SYSTEMMODE=true' /data/adb/magisk/config 2>/dev/null || " +
                "[ -e /system/etc/init/magisk ] || [ -L /system/etc/init/magisk ] || " +
                "[ -f /system/etc/init/magisk/install-manifest.json ] || " +
                "[ -f /data/adb/kitsune/system-mode/install-manifest.json ] || " +
                "[ -e /system/etc/init/00-kitsune-magisk-rescue.rc ] || " +
                "[ -L /system/etc/init/00-kitsune-magisk-rescue.rc ] || " +
                "[ -e /system/etc/init/hw/00-kitsune-magisk-rescue.rc ] || " +
                "[ -L /system/etc/init/hw/00-kitsune-magisk-rescue.rc ] || " +
                "[ -e /system/etc/init/.kitsune-system-mode-rescue ] || " +
                "[ -L /system/etc/init/.kitsune-system-mode-rescue ] || " +
                "[ -e /system/etc/init/hw/.kitsune-system-mode-rescue ] || " +
                "[ -L /system/etc/init/hw/.kitsune-system-mode-rescue ] || " +
                "[ -L /system/etc/init/magisk.rc ] || " +
                "[ -L /system/etc/init/hw/magisk.rc ] || " +
                "{ [ -f /system/addon.d/99-magisk.sh ] && " +
                "grep -qx 'SYSTEMINSTALL=true' /system/addon.d/99-magisk.sh && " +
                "grep -Fq '/system/etc/init/magisk' /system/addon.d/99-magisk.sh; } || " +
                "[ -e /system/addon.d/magisk ] || [ -L /system/addon.d/magisk ] || " +
                "{ [ -f /system/etc/init/bootanim.rc ] && " +
                "grep -Fq '/system/etc/init/magisk' /system/etc/init/bootanim.rc && " +
                "grep -Fq -- '--setup-sbin' /system/etc/init/bootanim.rc && " +
                "grep -Fq -- '--post-fs-data' /system/etc/init/bootanim.rc; } || " +
                "[ -e /system/etc/init/bootanim.rc.gz ] || " +
                "[ -L /system/etc/init/bootanim.rc.gz ] || " +
                "[ -e /vendor/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -L /vendor/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -e /odm/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -L /odm/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -e /system/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -L /system/etc/selinux/precompiled_sepolicy.gz ] || " +
                "[ -e /system_root/sepolicy.gz ] || [ -L /system_root/sepolicy.gz ] || " +
                "[ -e /system_root/sepolicy_debug.gz ] || " +
                "[ -L /system_root/sepolicy_debug.gz ] || " +
                "[ -e /system_root/sepolicy.unlocked.gz ] || " +
                "[ -L /system_root/sepolicy.unlocked.gz ] || " +
                "grep -qs '^# KitsuneMagisk System Mode schema ' " +
                "/system/etc/init/magisk.rc /system/etc/init/hw/magisk.rc " +
                "/vendor/etc/init/magisk.rc /odm/etc/init/magisk.rc " +
                "/product/etc/init/magisk.rc /system_ext/etc/init/magisk.rc"
        return command.sh().isSuccess
    }

    private fun systemModeNeedsManagedPath(): Boolean {
        val state = systemModeState()
        val footprint = hasSystemModeFootprint()
        val terminalMarker = systemModeTerminalMarkerPresent()
        val stateStorage = systemModeStateStoragePresent()
        if (state == "UNINSTALLED" && !footprint && !terminalMarker && !stateStorage)
            return false
        return terminalMarker || systemModeTransactionPresent() || stateStorage || footprint
    }

    private fun rejectOrdinaryInstallOverSystemMode(): Boolean {
        if (!systemModeNeedsManagedPath())
            return false
        console.add("! A System Mode installation or recovery is pending")
        console.add("! Use the explicit System Mode action; ordinary install is blocked")
        return true
    }

    protected suspend fun patchFile(file: Uri): Boolean {
        if (!extractFiles(filePatch = true)) return false
        return inputControl?.read { processFile(file) } ?: processFile(file)
    }

    protected suspend fun direct() =
        !rejectOrdinaryInstallOverSystemMode() && findImage() && extractFiles() && patchBoot(direct = true) && flashBoot()

    protected suspend fun directSystem(consent: String?): Boolean {
        if (!SystemModeConsent.consume(consent)) {
            console.add("! System Mode confirmation is missing or expired")
            return false
        }
        if (!Info.isRooted || Build.VERSION.SDK_INT < 25) {
            console.add("! System Mode requires bootstrap root on Android 7.1 or newer")
            return false
        }
        if (Info.hasMagiskState && !Info.isSystemMode) {
            console.add("! Ordinary Magisk is already installed")
            console.add("! Use the normal Magisk installation path on this device")
            return false
        }
        if (!extractFiles(systemMode = true))
            return false

        return runSystemMode("install")
    }

    private suspend fun runSystemMode(action: String): Boolean {
        systemModeOperation = true
        com.topjohnwu.magisk.core.model.ManagerDiagnostics.lastSystemOperation = action
        com.topjohnwu.magisk.core.model.ManagerDiagnostics.lastSystemSuccess = null
        val result = RootUtils.runSystemMode(action, installDir.path, AppApkPath) { console.add(it) }
        if (result == null) {
            console.add("! Root worker disconnected; restart once to recover the transaction")
            console.add("! Installer files have been retained for recovery")
            return false
        }
        com.topjohnwu.magisk.core.model.ManagerDiagnostics.lastSystemSuccess = result == 0
        if (!installDir.deleteRecursively())
            console.add("! Could not remove the completed installer working directory")
        return result == 0
    }

    protected suspend fun secondSlot(): Boolean {
        if (rejectOrdinaryInstallOverSystemMode()) return false
        val slot = when (Info.slot) {
            "_a" -> "_b"
            "_b" -> "_a"
            else -> {
                console.add("! Unable to identify the inactive slot")
                return false
            }
        }
        console.add("- Target slot: $slot")
        if (!findImage(slot, inactive = true) || !extractFiles()) return false
        if (!"check_ota_slot \"$installDir/bootctl\" $slot".sh().isSuccess) {
            console.add("! Boot control could not confirm the inactive slot")
            return false
        }
        return patchBoot(direct = true) && flashBoot() && postOTA(slot)
    }

    protected suspend fun fixEnv() =
        !rejectOrdinaryInstallOverSystemMode() && extractFiles() && "fix_env $installDir".sh().isSuccess

    protected fun restore() =
        !rejectOrdinaryInstallOverSystemMode() && findImage() && "restore_imgs $srcBoot".sh().isSuccess

    protected suspend fun recoverSystemMode() =
        extractFiles(systemMode = true) && runSystemMode("recover")

    protected suspend fun uninstall(): Boolean {
        val state = systemModeState()
        val footprint = hasSystemModeFootprint()
        val terminalMarker = systemModeTerminalMarkerPresent()
        val transaction = systemModeTransactionPresent()
        val stateStorage = systemModeStateStoragePresent()
        if (state == "UNINSTALLED" && !footprint && !terminalMarker && !stateStorage)
            return "run_uninstaller $AppApkPath".sh().isSuccess
        if (!terminalMarker && !transaction && !stateStorage && !footprint)
            return "run_uninstaller $AppApkPath".sh().isSuccess
        if (state !in systemModeStates) {
            console.add("! System Mode artifacts exist without a valid transaction state")
            console.add("! Ordinary uninstall is blocked; use verified recovery")
            return false
        }
        if (!extractFiles(systemMode = true))
            return false

        return runSystemMode("uninstall")
    }

    @WorkerThread
    protected abstract suspend fun operations(): Boolean

    open suspend fun exec(): Boolean {
        if (!haveActiveSession.compareAndSet(false, true))
            return false
        var success = false
        return try {
            success = withContext(Dispatchers.IO) { operations() }
            success
        } finally {
            try {
                if (::installDir.isInitialized &&
                    (isolatedPatch || !success && !systemModeOperation)
                ) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        cleanupInstallationFiles(console) {
                            Shell.cmd("rm -rf \"$installDir\"").exec().isSuccess
                        }
                    }
                }
            } finally {
                haveActiveSession.set(false)
            }
        }
    }

    companion object {
        private val installScripts = listOf(
            "util_functions.sh",
            "boot_patch.sh",
            "addon.d.sh",
            "app_functions.sh",
            "uninstaller.sh",
            "module_installer.sh",
            "kitsune_system_install.sh",
            "kitsune_system_launcher.sh",
            "kitsune_system_rescue.sh",
            "system_mode_transaction.sh",
            "system_mode_verify.sh",
            "stub.apk",
        )
        private var haveActiveSession = AtomicBoolean(false)
        private val systemModeStates = setOf(
            "PREFLIGHTED",
            "STAGED",
            "COMMITTED",
            "BOOT_VERIFIED",
            "UNINSTALLED",
            "ROLLBACK_REQUIRED",
            "ROLLING_BACK",
            "FAILED",
        )
    }
}

abstract class ConsoleInstaller(
    console: MutableList<String>,
    logs: MutableList<String>
) : MagiskInstallImpl(console, logs) {
    override suspend fun exec(): Boolean {
        val success = super.exec()
        if (success) {
            console.add("- All done!")
        } else {
            console.add("! Installation failed")
        }
        return success
    }
}

abstract class CallBackInstaller : MagiskInstallImpl(DummyList, DummyList) {
    suspend fun exec(callback: (Boolean) -> Unit): Boolean {
        val success = exec()
        callback(success)
        return success
    }
}

class MagiskInstaller {

    class Patch(
        private val uri: Uri,
        console: MutableList<String>,
        logs: MutableList<String>,
        private val destination: String? = null,
        override val inputControl: FileInputControl? = null
    ) : ConsoleInstaller(console, logs) {
        override val outputDirectory get() = destination ?: super.outputDirectory
        override suspend fun operations() = patchFile(uri)
    }

    class Download(
        private val url: String,
        console: MutableList<String>,
        logs: MutableList<String>,
        override val inputControl: FileInputControl? = null
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = patchFile(url.toUri())
    }

    class SecondSlot(
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = secondSlot()
    }

    class Direct(
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = direct()
    }

    class SystemMode(
        private val consent: String?,
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = directSystem(consent)
    }

    class Emulator(
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = fixEnv()
    }

    class SystemModeRecovery(
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = recoverSystemMode()
    }

    class Uninstall(
        console: MutableList<String>,
        logs: MutableList<String>
    ) : ConsoleInstaller(console, logs) {
        override suspend fun operations() = uninstall()

        override suspend fun exec(): Boolean {
            val success = super.exec()
            if (success) {
                UiThreadHandler.handler.postDelayed(3000) {
                    if (systemModeOperation)
                        RootUtils.uninstallSelf()
                    else
                        Shell.cmd("pm uninstall ${context.packageName}").exec()
                }
            }
            return success
        }
    }

    class Restore : CallBackInstaller() {
        override suspend fun operations() = restore()
    }

    class FixEnv : CallBackInstaller() {
        override suspend fun operations() = fixEnv()
    }
}
