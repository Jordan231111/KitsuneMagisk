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

    /** Inspect the primary only. This does not vouch for the remaining bytes. */
    suspend fun inspect(): List<Partition> {
        val (table, entries) = readPrimary(object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        })
        return partitions(table, entries)
    }

    /** Observe each partition in order, preserving all bytes including gaps. */
    suspend fun copyVerified(
        output: OutputStream,
        observe: (Partition, ByteArray, Int) -> Unit = { _, _, _ -> }
    ) = reconstruct(output, emptyMap(), { _, _ -> }, observe)

    /** Stage an already-open stream. This method owns and closes [input]. */
    suspend fun stageIn(
        directory: File,
        replacements: Map<Partition, File>,
        onProgress: (written: Long, total: Long) -> Unit = { _, _ -> }
    ): Staged = stage(directory, replacements, onProgress) { write ->
        input.use { write(this) }
    }

    companion object {
        /**
         * Open a fresh channel for the inspected source. Keep the pending file private until
         * the payload reaches verified EOF and the entry, archive and source all close.
         */
        suspend fun stageArchiveIn(
            directory: File,
            replacements: Map<Partition, File>,
            openSource: () -> DataChannel,
            onProgress: (written: Long, total: Long) -> Unit = { _, _ -> }
        ): Staged = stage(directory, replacements, onProgress) { write ->
            withContext(Dispatchers.IO) {
                openSource().use { channel ->
                    PatchFileClassifier(channel).use { file ->
                        if (file.type != PatchFileClassifier.Type.RecoveryGpt) {
                            throw IOException("Expected a recovery image")
                        }
                        file.openStream().use { input ->
                            write(RecoveryGptProcessor(input, file.size))
                        }
                    }
                }
            }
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

    private suspend fun reconstruct(
        output: OutputStream,
        replacements: Map<Partition, File>,
        progress: (Long, Long) -> Unit,
        observe: (Partition, ByteArray, Int) -> Unit
    ) {
        val (table, entries) = readPrimary(output)
        val parts = partitions(table, entries)
        val lengths = replacements.mapValues { (target, file) ->
            verify(parts.singleOrNull { it.name == target.name } == target, "ambiguous or changed partition")
            val length = file.length()
            verify(file.isFile && length in 1L..target.length, "replacement length")
            length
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
            var remaining = lengths.getValue(part)
            DataInputStream(replacement.inputStream()).use { image ->
                transfer(end, output, progress) { count ->
                    val n = minOf(remaining, count.toLong()).toInt()
                    image.readFully(buffer, 0, n)
                    buffer.fill(0, n, count)
                    remaining -= n
                }
                verify(remaining == 0L && image.read() == -1, "replacement changed size")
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
