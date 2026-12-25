package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.magisk.update.UpdateMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Single-pass reader for 512-byte-sector Aluminium recovery images. The caller
 * owns streams for [inspect] and [copyVerified]. Only commit after verified EOF,
 * because a bad backup table or an outer ZIP error can surface on the last read.
 */
internal class RecoveryGptProcessor(private val input: InputStream, private val size: Long) {
    data class Partition(val name: String, val offset: Long, val length: Long)

    /** Owns just the two extracted input files, never the archive or replacement files. */
    class Prepared internal constructor(
        val initBoot: File, val vendorBoot: File,
        val initPartition: Partition, val vendorPartition: Partition,
        val size: Long, val sha256: String
    ) : java.io.Closeable {
        private val remaining = mutableListOf(initBoot, vendorBoot)

        @Volatile
        internal var closed = false
            private set

        @Synchronized
        override fun close() {
            // Revoke staging immediately, but allow retrying only failed deletions.
            closed = true
            discardInputs(remaining)
        }
    }

    // The review describes exactly the bytes written, including gaps, padding and backup GPT.
    // Ownership passes to the caller only after the outer archive also closes successfully.
    class Staged(val file: File, val image: RecoveryUsbSession.Image) : java.io.Closeable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            if (!file.delete() && file.exists()) throw IOException("Could not remove staged recovery image")
            closed = true
        }
    }

    private val sector = 512
    private val lastLba = size / sector - 1
    private val buffer = ByteArray(256 * 1024)
    private var position = 0L

    private fun verify(valid: Boolean, reason: String) {
        if (!valid) throw IOException("Invalid recovery image: $reason")
    }

    private suspend fun read(bytes: ByteArray, length: Int = bytes.size) {
        var offset = 0
        while (offset < length) {
            currentCoroutineContext().ensureActive()
            val count = input.read(bytes, offset, length - offset)
            if (count <= 0) throw EOFException("Truncated recovery image at $position")
            position += count
            offset += count
        }
    }

    private suspend fun transfer(
        end: Long,
        output: OutputStream,
        progress: (Long, Long) -> Unit = { _, _ -> },
        prepare: (Int) -> Unit = {}
    ) {
        verify(end in position..size, "invalid extent")
        while (position < end) {
            val count = minOf(buffer.size.toLong(), end - position).toInt()
            read(buffer, count)
            prepare(count)
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, count)
            progress(position, size)
        }
    }

    private fun crc32(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private fun header(bytes: ByteArray, primary: Boolean): ByteBuffer {
        val table = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        verify(String(bytes, 0, 8, Charsets.US_ASCII) == "EFI PART", "GPT signature")
        val length = table.getInt(12)
        verify(table.getInt(8) == 0x10000 && length in 92..sector, "GPT header size or revision")
        val data = bytes.copyOf(length)
        data.fill(0, 16, 20)
        verify(crc32(data) == table.getInt(16), "GPT header checksum")
        verify(table.getLong(24) == (if (primary) 1L else lastLba) &&
            table.getLong(32) == (if (primary) lastLba else 1L), "GPT header location")
        return table
    }

    private fun partitions(table: ByteBuffer, bytes: ByteArray): List<Partition> {
        verify(crc32(bytes) == table.getInt(88), "GPT entry checksum")
        val entries = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val first = table.getLong(40)
        val last = table.getLong(48)
        val parts = mutableListOf<Partition>()
        for (base in bytes.indices step table.getInt(84)) {
            if (entries.getLong(base) == 0L && entries.getLong(base + 8) == 0L) continue
            val start = entries.getLong(base + 32)
            val end = entries.getLong(base + 40)
            verify(start in first..last && end in start..last, "partition bounds")
            val name = String(bytes, base + 56, 72, Charsets.UTF_16LE).substringBefore('\u0000')
            parts.add(Partition(name, start * sector, (end - start + 1) * sector))
        }
        parts.sortBy { it.offset }
        for ((a, b) in parts.zipWithNext()) {
            verify(a.offset + a.length <= b.offset, "overlapping partitions")
        }
        for (name in listOf("init_boot_a", "vendor_boot_b")) {
            verify(parts.count { it.name == name } == 1, "missing or duplicate $name")
        }
        return parts
    }

    private suspend fun readPrimary(output: OutputStream): Pair<ByteBuffer, ByteArray> {
        verify(position == 0L && size % sector == 0L && lastLba >= 67, "disk size")
        val mbr = ByteArray(sector)
        read(mbr)
        verify(mbr[510] == 0x55.toByte() && mbr[511] == 0xaa.toByte(), "MBR signature")
        val bytes = ByteArray(sector)
        read(bytes)
        val table = header(bytes, true)
        val count = table.getInt(80)
        val stride = table.getInt(84)
        // Bound the allocation and all sector arithmetic before using disk values.
        verify(count in 1..1024 && stride in 128..4096 && stride.countOneBits() == 1, "entry dimensions")
        val length = count * stride
        val sectors = (length + sector - 1) / sector
        val entryLba = table.getLong(72)
        val first = table.getLong(40)
        val last = table.getLong(48)
        verify(first in 34L..last && last < lastLba - maxOf(32, sectors), "usable sectors")
        // A primary-only inspection must not stream gigabytes of claimed padding.
        verify(entryLba in 2L..minOf(2048L, first - sectors), "entry location")
        output.write(mbr)
        output.write(bytes)
        transfer(entryLba * sector, output)
        val entries = ByteArray(length)
        read(entries)
        return table to entries
    }

    /** Check the complete stream without allocating a disk-sized staging file. */
    suspend fun inspect(): List<Partition> {
        var verified = emptyList<Partition>()
        reconstruct(discard, emptyMap(), { _, _ -> }, { verified = it }) { _, _, _ -> }
        return verified
    }

    /** Observe each partition in order, preserving all bytes including gaps. */
    suspend fun copyVerified(
        output: OutputStream,
        observe: (Partition, ByteArray, Int) -> Unit = { _, _, _ -> }
    ) = reconstruct(output, emptyMap(), { _, _ -> }, observe = observe)

    /** Stage an already-open stream. This method owns and closes [input]. */
    suspend fun stageIn(
        directory: File,
        replacements: Map<Partition, File>,
        onProgress: (written: Long, total: Long) -> Unit = { _, _ -> }
    ): Staged = stage(directory, replacements, onProgress) { write ->
        input.use { write(this) }
    }

    companion object {
        private val discard = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }

        private fun discardInputs(files: MutableList<File>, failure: Throwable? = null) {
            var error = failure
            val remaining = files.iterator()
            while (remaining.hasNext()) {
                val file = remaining.next()
                try {
                    if (!file.delete() && file.exists()) throw IOException("Could not remove recovery input")
                    remaining.remove()
                } catch (e: Exception) {
                    if (error == null) error = e else error.addSuppressed(e)
                }
            }
            if (failure == null && error != null) throw error
        }

        // Hash the expanded source before any replacement, including both GPTs and all gaps.
        private suspend fun <T> readArchive(
            openSource: () -> DataChannel, digest: MessageDigest, observer: MessageDigest? = null,
            read: suspend (RecoveryGptProcessor) -> T
        ): T = withContext(Dispatchers.IO) {
            ensureActive()
            openSource().use { channel ->
                PatchFileClassifier(channel).use { file ->
                    if (file.type != PatchFileClassifier.Type.RecoveryGpt) {
                        throw IOException("Expected a recovery image")
                    }
                    val source = DigestInputStream(file.openStream(), digest)
                    val stream = if (observer == null) source else DigestInputStream(source, observer)
                    stream.use { read(RecoveryGptProcessor(it, file.size)) }
                }
            }
        }

        /**
         * Validate the complete disk in one pass. Only the two required partitions occupy
         * private storage. The optional copy sink and independent digest remain caller-owned.
         */
        suspend fun prepareArchiveIn(
            directory: File,
            openSource: () -> DataChannel,
            copyTo: OutputStream? = null,
            observeSource: MessageDigest? = null,
            onProgress: (read: Long, total: Long) -> Unit = { _, _ -> }
        ): Prepared {
            val owned = mutableListOf<File>()
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                val prepared = readArchive(openSource, digest, observeSource) { reader ->
                    if (!directory.isDirectory) throw IOException("Recovery input directory unavailable")
                    fun reserve(prefix: String) = File.createTempFile(prefix, ".part", directory).also { owned.add(it) }
                    val init = reserve("recovery-init-")
                    val vendor = reserve("recovery-vendor-")
                    lateinit var initPart: Partition
                    lateinit var vendorPart: Partition
                    init.outputStream().use { first ->
                        vendor.outputStream().use { second ->
                            reader.reconstruct(copyTo ?: discard, emptyMap(), onProgress, { parts ->
                                initPart = parts.single { it.name == "init_boot_a" }
                                vendorPart = parts.single { it.name == "vendor_boot_b" }
                                if (directory.usableSpace < initPart.length + vendorPart.length) {
                                    throw IOException("Not enough space for recovery inputs")
                                }
                            }) { part, bytes, count ->
                                when (part) {
                                    initPart -> first.write(bytes, 0, count)
                                    vendorPart -> second.write(bytes, 0, count)
                                    else -> Unit
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            first.fd.sync()
                            second.fd.sync()
                        }
                    }
                    Prepared(init, vendor, initPart, vendorPart, reader.size, UpdateMetadata.toHex(digest.digest()))
                }
                // Even a correct primary table can precede a bad backup, ZIP CRC or source close.
                currentCoroutineContext().ensureActive()
                if (prepared.initBoot.length() != prepared.initPartition.length ||
                    prepared.vendorBoot.length() != prepared.vendorPartition.length
                ) throw IOException("Incomplete recovery inputs")
                onProgress(prepared.size, prepared.size)
                currentCoroutineContext().ensureActive()
                return prepared
            } catch (failure: Throwable) {
                discardInputs(owned, failure)
                throw failure
            }
        }

        // A recovery disk supplies a v4 generic ramdisk. Never pass a kernel,
        // vendor boot image or a truncated header to the ordinary boot patcher.
        fun checkInitBoot(file: File, capacity: Long) {
            val length = file.length()
            val bytes = ByteArray(44)
            DataInputStream(file.inputStream()).use { it.readFully(bytes) }
            val header = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
            if (length !in 4097L..capacity ||
                String(bytes, 0, 8, Charsets.US_ASCII) != "ANDROID!" ||
                header.getInt(8) != 0 || header.getInt(12).toLong() !in 1L..length - 4096 ||
                header.getInt(20) != 1584 || header.getInt(40) != 4
            ) throw IOException("Expected a complete Android v4 init_boot image")
        }

        /** Only return after the second read matches the disk that supplied the inputs. */
        private suspend fun <T> replay(
            prepared: Prepared,
            openSource: () -> DataChannel,
            write: suspend (RecoveryGptProcessor) -> T
        ): T {
            if (prepared.closed) throw IOException("Recovery inputs are closed")
            val digest = MessageDigest.getInstance("SHA-256")
            val result = readArchive(openSource, digest) { reader ->
                reader.verify(reader.size == prepared.size, "source size changed")
                write(reader)
            }
            if (prepared.closed) throw IOException("Recovery inputs are closed")
            if (UpdateMetadata.toHex(digest.digest()) != prepared.sha256) {
                throw IOException("Recovery source changed")
            }
            return result
        }

        /** The stream must remain unpublished until the caller closes it and verifies readback. */
        suspend fun writePatchedArchive(
            prepared: Prepared, patched: File, openSource: () -> DataChannel,
            output: OutputStream, onProgress: (Long, Long) -> Unit
        ): RecoveryUsbSession.Image {
            val digest = MessageDigest.getInstance("SHA-256")
            val stream = DigestOutputStream(output, digest)
            replay(prepared, openSource) { reader ->
                reader.reconstruct(stream, mapOf(prepared.initPartition to patched), onProgress) { _, _, _ -> }
            }
            return RecoveryUsbSession.Image(prepared.size, UpdateMetadata.toHex(digest.digest()))
        }

        suspend fun verifyOutput(
            expected: RecoveryUsbSession.Image, input: InputStream, onProgress: (Long, Long) -> Unit
        ) {
            val digest = MessageDigest.getInstance("SHA-256")
            val data = DigestInputStream(input, digest)
            RecoveryGptProcessor(data, expected.size).reconstruct(discard, emptyMap(), onProgress) { _, _, _ -> }
            if (UpdateMetadata.toHex(digest.digest()) != expected.sha256) {
                throw IOException("Recovery image readback failed")
            }
        }

        suspend fun stageArchiveIn(
            directory: File,
            prepared: Prepared,
            replacements: Map<Partition, File>,
            openSource: () -> DataChannel,
            onProgress: (written: Long, total: Long) -> Unit = { _, _ -> }
        ): Staged {
            if (prepared.closed) throw IOException("Recovery inputs are closed")
            if (replacements.size !in 1..2) throw IOException("Invalid recovery replacement count")
            val targets = replacements.toMap()
            if (targets.keys.any { it != prepared.initPartition && it != prepared.vendorPartition }) {
                throw IOException("Unexpected recovery replacement")
            }
            return stage(directory, targets, onProgress) { write -> replay(prepared, openSource, write) }
        }

        /**
         * Supply immutable files for the selected extents in a private working directory.
         * Short images are zero-padded. Close the result after review, cancellation or transfer.
         */
        private suspend fun stage(
            directory: File,
            replacements: Map<Partition, File>,
            onProgress: (Long, Long) -> Unit,
            withSource: suspend (suspend (RecoveryGptProcessor) -> File) -> File
        ): Staged {
            val digest = MessageDigest.getInstance("SHA-256")
            var pending: File? = null
            var total = 0L
            try {
                val staged = withSource { reader ->
                    withContext(Dispatchers.IO) {
                        reader.verify(replacements.size in 1..1024, "replacement count")
                        total = reader.size
                        if (!directory.isDirectory || directory.usableSpace < total) {
                            throw IOException("Recovery staging directory unavailable or too small")
                        }
                        val file = File.createTempFile("recovery-", ".part", directory)
                        pending = file
                        file.outputStream().use { out ->
                            DigestOutputStream(out, digest).use { stream ->
                                reader.reconstruct(stream, replacements.toMap(), onProgress) { _, _, _ -> }
                                ensureActive()
                                out.fd.sync()
                            }
                        }
                        file
                    }
                }
                currentCoroutineContext().ensureActive()
                if (staged.length() != total) throw IOException("Incomplete staged recovery image")
                onProgress(total, total)
                currentCoroutineContext().ensureActive()
                return Staged(staged, RecoveryUsbSession.Image(total, UpdateMetadata.toHex(digest.digest())))
            } catch (failure: Throwable) {
                if (pending?.delete() == false) {
                    failure.addSuppressed(IOException("Could not remove incomplete recovery image"))
                }
                throw failure
            }
        }
    }

    private class Replacement(val length: Long, val digest: ByteArray)

    private suspend fun snapshot(file: File, limit: Long): Replacement {
        val length = file.length()
        verify(file.isFile && length in 1L..limit, "replacement length")
        val digest = MessageDigest.getInstance("SHA-256")
        DataInputStream(file.inputStream()).use { source ->
            var remaining = length
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val n = minOf(remaining, buffer.size.toLong()).toInt()
                source.readFully(buffer, 0, n)
                digest.update(buffer, 0, n)
                remaining -= n
            }
            verify(source.read() == -1, "replacement changed size")
        }
        return Replacement(length, digest.digest())
    }

    private suspend fun reconstruct(
        output: OutputStream,
        replacements: Map<Partition, File>,
        progress: (Long, Long) -> Unit,
        onPartitions: (List<Partition>) -> Unit = {},
        observe: (Partition, ByteArray, Int) -> Unit
    ) {
        val (table, entries) = readPrimary(output)
        val parts = partitions(table, entries)
        onPartitions(parts)
        // Record the selected bytes before processing potentially large gaps.
        // Length alone cannot detect a same-size edit while a disk is staged.
        val snapshots = replacements.mapValues { (target, file) ->
            verify(parts.singleOrNull { it.name == target.name } == target, "ambiguous or changed partition")
            snapshot(file, target.length)
        }
        output.write(entries)
        progress(position, size)
        for (part in parts) {
            transfer(part.offset, output, progress)
            val end = part.offset + part.length
            val replacement = replacements[part]
            if (replacement == null) {
                transfer(end, output, progress) { count -> observe(part, buffer, count) }
                continue
            }
            // Consume even replaced source bytes so the archive can check its size and CRC.
            val expected = snapshots.getValue(part)
            var remaining = expected.length
            val actual = MessageDigest.getInstance("SHA-256")
            DataInputStream(replacement.inputStream()).use { image ->
                transfer(end, output, progress) { count ->
                    val n = minOf(remaining, count.toLong()).toInt()
                    image.readFully(buffer, 0, n)
                    actual.update(buffer, 0, n)
                    buffer.fill(0, n, count)
                    remaining -= n
                }
                verify(remaining == 0L && image.read() == -1, "replacement changed size")
                verify(actual.digest().contentEquals(expected.digest), "replacement content changed")
            }
        }
        // Aluminium recovery places the backup array just before the final sector.
        val backupLba = lastLba - (entries.size + sector - 1) / sector
        transfer(backupLba * sector, output, progress)
        val backup = ByteArray(entries.size)
        read(backup)
        verify(backup.contentEquals(entries), "inconsistent backup entries")
        output.write(backup)
        transfer(lastLba * sector, output, progress)
        val bytes = ByteArray(sector)
        read(bytes)
        val other = header(bytes, false)
        verify(other.getLong(72) == backupLba &&
            (40..71).all { table.get(it) == other.get(it) } &&
            (80..91).all { table.get(it) == other.get(it) }, "inconsistent backup header")
        currentCoroutineContext().ensureActive()
        verify(input.read() == -1, "unexpected trailing data")
        currentCoroutineContext().ensureActive()
        output.write(bytes)
        output.flush()
    }
}
