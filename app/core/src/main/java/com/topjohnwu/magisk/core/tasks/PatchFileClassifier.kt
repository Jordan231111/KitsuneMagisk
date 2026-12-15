package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.magisk.core.utils.ZipChannel
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipMethod
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * Inspect the format of a file to be patched, and locate the payload to process.
 *
 * Zip archives are inspected with [ZipChannel]; nested zips (e.g. the inner image zip
 * of factory images) are transparently inspected instead of the outer archive.
 *
 * Based on [type], the payload can be accessed with:
 * - [openChannel]: random access, required for [Type.PayloadBin] and [Type.RawFile].
 *   Payloads within zip archives must be STORED.
 * - [openStream]: sequential access, sufficient for all other types.
 *   Payloads within zip archives are decompressed transparently.
 *
 * The classifier does not take ownership of the input channel. Both the input channel
 * and the classifier must remain open while using channels or streams of the payload.
 */
class PatchFileClassifier @Throws(IOException::class) constructor(
    input: DataChannel
) : Closeable {

    enum class Type {
        /** A raw image file, e.g. boot.img */
        RawFile,
        /** A zip archive containing boot images, e.g. factory images */
        BootZip,
        /** An A/B OTA payload, e.g. payload.bin in OTA packages */
        PayloadBin,
        /** An Aluminium OS recovery image */
        RecoveryGpt,
        /** A tar archive, e.g. Samsung firmware AP tar */
        Tar,
    }

    private val zips = mutableListOf<ZipChannel>()
    private val entryNames = mutableListOf<String>()

    // The channel containing the payload: either the payload itself when entry is null,
    // or the zip archive (the last element of zips) containing the payload entry.
    private var channel = input
    private var entry: ZipArchiveEntry? = null

    val type: Type

    init {
        try {
            type = classify()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** Decompressed size of the payload. */
    val size: Long get() = entry?.size ?: channel.size()

    /** Raw (compressed) size of the payload in the source channel. */
    val rawSize: Long get() = entry?.let {
        if (it.method == ZipMethod.DEFLATED.code) it.compressedSize else it.size
    } ?: channel.size()

    /**
     * Path of the payload within (nested) zip archives, null if the input itself is the payload.
     */
    val entryPath: String? get() = if (entryNames.isEmpty()) null else entryNames.joinToString("/")

    /**
     * Get a [DataChannel] of the payload. Payloads in zip archives must be STORED.
     * The caller is responsible for closing the returned channel.
     */
    @Throws(IOException::class)
    fun openChannel(): DataChannel {
        val entry = entry ?: return channel.slice(0, channel.size())
        return zips.last().open(entry)
    }

    /**
     * Get an [InputStream] of the payload, decompressed if required.
     * The caller is responsible for closing the returned stream.
     */
    @Throws(IOException::class)
    fun openStream(rawWrapper: (InputStream) -> InputStream = { it }): InputStream {
        val entry = entry ?: return rawWrapper(channel.stream())
        return zips.last().openStream(entry, rawWrapper)
    }

    fun otaMetadata(): String? {
        val archive = zips.lastOrNull() ?: return null
        val metadata = archive.unique("OTA metadata") { it.name == "META-INF/com/android/metadata" } ?: return null
        if (metadata.size !in 1L..1024L * 1024) return null
        return archive.openStream(metadata).bufferedReader().use { it.readText() }
    }

    override fun close() {
        zips.asReversed().forEach { it.close() }
        zips.clear()
    }

    private fun classify(): Type {
        repeat(MAX_ZIP_DEPTH + 1) {
            val head = ByteArray(minOf(HEAD_SIZE.toLong(), channel.size()).toInt())
            if (head.size < 4 || channel.read(ByteBuffer.wrap(head), 0) != head.size) {
                throw IOException("Invalid input file")
            }

            when {
                head.matches(257, TAR_MAGIC) -> return Type.Tar
                head.matches(512, GPT_MAGIC) -> return Type.RecoveryGpt
                head.matches(0, PAYLOAD_MAGIC) -> return Type.PayloadBin
                !head.matches(0, ZIP_MAGIC) -> {
                    if (head.size < 512 || zips.isNotEmpty()) throw IOException("Invalid image or nested zip")
                    return Type.RawFile
                }
            }

            val zip = ZipChannel(channel)
            zips.add(zip)

            zip.unique("OTA payloads") { it.name == "payload.bin" }?.let { return found(it, Type.PayloadBin) }
            findBootImage(zip)?.let { return found(it, Type.BootZip) }

            // Factory images contain the actual images in an inner zip
            val imageZip = zip.unique("factory image archives") {
                val name = it.name.substringAfterLast('/')
                name.startsWith("image-") && name.endsWith(".zip")
            }
            if (imageZip != null) {
                entryNames.add(imageZip.name)
                channel = zip.open(imageZip)
                return@repeat
            }

            // Mica uses android-desktop_signed_recovery_image.bin.
            zip.unique("recovery images") {
                val name = it.name.substringAfterLast('/')
                name == "recovery_image.bin" || name.endsWith("_recovery_image.bin")
            }?.let { return found(it, Type.RecoveryGpt) }

            throw IOException("No supported files found in zip")
        }
        throw IOException("Too many nested zip archives")
    }

    private fun found(entry: ZipArchiveEntry, type: Type): Type {
        this.entry = entry
        entryNames.add(entry.name)
        return type
    }

    // Prefer init_boot over boot, but never choose between peers by archive order.
    private fun findBootImage(zip: ZipChannel): ZipArchiveEntry? =
        zip.unique("init_boot images") { it.name.substringAfterLast('/') == "init_boot.img" }
            ?: zip.unique("boot images") { it.name.substringAfterLast('/') == "boot.img" }

    private inline fun ZipChannel.unique(kind: String, matches: (ZipArchiveEntry) -> Boolean): ZipArchiveEntry? {
        var result: ZipArchiveEntry? = null
        for (candidate in entries) {
            if (!matches(candidate)) continue
            if (result != null) throw IOException("Multiple $kind in zip")
            result = candidate
        }
        return result
    }

    private fun ByteArray.matches(offset: Int, magic: ByteArray): Boolean {
        if (offset + magic.size > size) return false
        return magic.indices.all { this[offset + it] == magic[it] }
    }

    companion object {
        private const val HEAD_SIZE = 1024
        private const val MAX_ZIP_DEPTH = 3
        private val GPT_MAGIC = "EFI PART".toByteArray()
        private val TAR_MAGIC = "ustar".toByteArray()
        private val PAYLOAD_MAGIC = "CrAU".toByteArray()
        private val ZIP_MAGIC = "PK\u0003\u0004".toByteArray()
    }
}
