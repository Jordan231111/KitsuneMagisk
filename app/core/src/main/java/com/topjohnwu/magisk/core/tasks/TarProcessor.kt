package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Config
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.ktx.copyAll
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.nio.ExtendedFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Patch boot images in tar firmware packages (e.g. Samsung AP tar files).
 *
 * A single-use, two-phase processor; the caller patches the boot image in between:
 * 1. [start]: extract boot images from the input tar into [workingDir], and copy all
 *    other entries to the output tar. Returns the image to be patched.
 * 2. [finish]: write the patched image to the output tar and finalize the archive.
 *
 * [start] closes the input stream. The caller owns the output stream and is
 * responsible for closing it.
 */
class TarProcessor(
    private val workingDir: ExtendedFile,
    output: OutputStream,
    private val console: MutableList<String>,
    private val logs: MutableList<String>,
) {
    class NoBootException : IOException()

    private val tarOut = TarArchiveOutputStream(output).apply {
        setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR)
        setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
    }

    // The image selected by start() and written by finish().
    private lateinit var target: BootItem

    @Throws(IOException::class)
    suspend fun start(input: InputStream): ExtendedFile {
        val tarIn = object : TarArchiveInputStream(input.buffered(1024 * 1024)) {
            // Commons Compress reports both a short header and end of input
            // as null. Only accept either after a complete zero end record.
            override fun readRecord(): ByteArray? {
                val record = super.readRecord()
                if (record == null && !isAtEOF) throw IOException("Missing or truncated TAR record")
                return record
            }
        }
        return tarIn.use { processEntries(tarIn) }
    }

    @Throws(IOException::class)
    private suspend fun processEntries(tarIn: TarArchiveInputStream): ExtendedFile {
        console.add("- Processing tar file")
        var entry: TarArchiveEntry? = tarIn.nextEntry

        fun decompressedStream(): InputStream {
            val stream = if (tarIn.currentEntry.name.endsWith(".lz4"))
                FramedLZ4CompressorInputStream(tarIn, true) else tarIn
            return NoAvailableStream(stream)
        }

        var boot: BootItem? = null
        var initBoot: BootItem? = null
        var recovery: BootItem? = null
        var sawMetadata = false

        while (entry != null) {
            if (!entry.isCheckSumOK) throw IOException("Invalid TAR header checksum")
            val imageName = entry.name.removeSuffix(".lz4")
            val bootItem: BootItem?
            if (imageName == "boot.img") {
                if (boot != null) throw IOException("Multiple boot images in TAR")
                bootItem = BootItem(entry)
                boot = bootItem
            } else if (imageName == "init_boot.img") {
                if (initBoot != null) throw IOException("Multiple init_boot images in TAR")
                bootItem = BootItem(entry)
                initBoot = bootItem
            } else if (Config.recovery && imageName == "recovery.img") {
                if (recovery != null) throw IOException("Multiple recovery images in TAR")
                bootItem = BootItem(entry)
                recovery = bootItem
            } else {
                bootItem = null
            }

            if (bootItem != null) {
                if (!entry.isFile || entry.isLink || entry.isSymbolicLink ||
                    !bootItem.name.matches(Regex("[A-Za-z0-9_.-]+"))) {
                    throw IOException("Invalid image entry")
                }
                console.add("-- Extracting: ${bootItem.name}")
                bootItem.file.newOutputStream().use {
                    if (decompressedStream().copyAll(it, 1024 * 1024) == 0L)
                        throw IOException("Empty image in TAR")
                }
            } else if (imageName == "vbmeta.img") {
                if (sawMetadata || !entry.isFile || entry.isLink || entry.isSymbolicLink)
                    throw IOException("Invalid or duplicate TAR metadata")
                sawMetadata = true
                if (entry.name == imageName) {
                    writeMetadata(entry, tarIn)
                } else {
                    // Only compressed members need staging to know their output size
                    // before the TAR header is written. Never allocate the expanded size.
                    val staged = File.createTempFile("archive-metadata-", ".part", AppContext.cacheDir)
                    try {
                        val metadata = entry
                        val size = staged.outputStream().use { decompressedStream().copyAll(it) }
                        entry = tarIn.nextEntry
                        metadata.name = imageName
                        metadata.size = size
                        staged.inputStream().use { writeMetadata(metadata, it) }
                    } finally {
                        if (!staged.delete()) console.add("! Could not remove temporary archive metadata")
                    }
                    continue
                }
            } else if (imageName == "userdata.img") {
                console.add("-- Skipping  : ${entry.name}")
            } else {
                console.add("-- Copying   : ${entry.name}")
                tarOut.putArchiveEntry(entry)
                tarIn.copyAll(tarOut)
                tarOut.closeArchiveEntry()
            }
            entry = tarIn.nextEntry ?: break
        }

        // Patch priority: recovery > init_boot > boot
        target = when {
            recovery != null -> {
                if (boot != null) {
                    // Repack boot image to prevent auto restore
                    val repack = Shell.cmd(
                        "(cd '$workingDir' && ./magiskboot unpack boot.img && " +
                            "./magiskboot repack boot.img && mv new-boot.img boot.img && " +
                            "./magiskboot cleanup)"
                    ).to(console, logs).exec()
                    if (!repack.isSuccess) throw IOException("Could not repack boot image")
                    boot.write()
                }
                initBoot?.write()
                recovery
            }
            initBoot != null -> {
                boot?.write()
                initBoot
            }
            boot != null -> boot
            else -> throw NoBootException()
        }
        return target.file
    }

    @Throws(IOException::class)
    suspend fun finish(patched: ExtendedFile) {
        target.write(patched)
        tarOut.finish()
    }

    private suspend fun writeMetadata(entry: TarArchiveEntry, source: InputStream) {
        val name = entry.name
        val rawData = ByteArray(minOf(entry.size, 256L).toInt())
        DataInputStream(source).readFully(rawData)
        // Valid vbmeta.img should be at least 256 bytes
        if (rawData.size >= 256) {
            // vbmeta partition exist, disable boot vbmeta patch
            Info.patchBootVbmeta = false
            console.add("-- Patching  : $name")

            // Patch flags to AVB_VBMETA_IMAGE_FLAGS_HASHTREE_DISABLED |
            // AVB_VBMETA_IMAGE_FLAGS_VERIFICATION_DISABLED
            ByteBuffer.wrap(rawData).putInt(120, 3)
        } else {
            console.add("-- Copying   : $name")
        }
        tarOut.putArchiveEntry(entry)
        tarOut.write(rawData)
        if (source.copyAll(tarOut) != entry.size - rawData.size)
            throw IOException("Short TAR metadata read")
        tarOut.closeArchiveEntry()
    }

    private class NoAvailableStream(s: InputStream) : FilterInputStream(s) {
        // Make sure available is never called on the actual stream and always return 0
        // to reduce max buffer size and avoid OOM
        override fun available() = 0
    }

    private inner class BootItem(private val entry: TarArchiveEntry) {
        val name = entry.name.removeSuffix(".lz4")
        val file: ExtendedFile = workingDir.getChildFile(name)

        // Write the image to the output tar, preserving the original entry's metadata
        suspend fun write(image: ExtendedFile = file) {
            val size = image.length()
            if (size <= 0) throw IOException("Empty output image in TAR")
            entry.name = name
            entry.size = size
            image.newInputStream().use {
                console.add("-- Writing   : $name")
                tarOut.putArchiveEntry(entry)
                if (it.copyAll(tarOut) != size) throw IOException("Short image write in TAR")
                tarOut.closeArchiveEntry()
            }
        }
    }
}
