package com.topjohnwu.magisk.core.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32

/**
 * Single-pass reader for 512-byte-sector Aluminium recovery images. The caller
 * owns both streams. Only commit a staged output after [copyVerified] returns,
 * because a bad backup table or an outer ZIP error can surface on the last read.
 */
internal class RecoveryGptProcessor(private val input: InputStream, private val size: Long) {
    data class Partition(val name: String, val offset: Long, val length: Long)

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

    private suspend fun transfer(end: Long, output: OutputStream) {
        verify(end in position..size, "invalid extent")
        while (position < end) {
            val count = minOf(buffer.size.toLong(), end - position).toInt()
            read(buffer, count)
            output.write(buffer, 0, count)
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
    ) {
        val (table, entries) = readPrimary(output)
        val parts = partitions(table, entries)
        output.write(entries)
        for (part in parts) {
            transfer(part.offset, output)
            val end = part.offset + part.length
            while (position < end) {
                val count = minOf(buffer.size.toLong(), end - position).toInt()
                read(buffer, count)
                observe(part, buffer, count)
                output.write(buffer, 0, count)
            }
        }
        // Aluminium recovery places the backup array just before the final sector.
        val backupLba = lastLba - (entries.size + sector - 1) / sector
        transfer(backupLba * sector, output)
        val backup = ByteArray(entries.size)
        read(backup)
        verify(backup.contentEquals(entries), "inconsistent backup entries")
        output.write(backup)
        transfer(lastLba * sector, output)
        val bytes = ByteArray(sector)
        read(bytes)
        val other = header(bytes, false)
        verify(other.getLong(72) == backupLba &&
            (40..71).all { table.get(it) == other.get(it) } &&
            (80..91).all { table.get(it) == other.get(it) }, "inconsistent backup header")
        verify(input.read() == -1, "unexpected trailing data")
        output.write(bytes)
        output.flush()
    }
}
