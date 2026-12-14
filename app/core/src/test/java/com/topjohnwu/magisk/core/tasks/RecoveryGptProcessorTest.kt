package com.topjohnwu.magisk.core.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32

class RecoveryGptProcessorTest {
    private val sector = 512
    private val end = 99
    private val size = (end + 1) * sector

    private fun fixture(
        second: String = "vendor_boot_b",
        from: Long = 45,
        to: Long = 48,
        changeHeader: (ByteBuffer) -> Unit = {}
    ): ByteArray {
        val image = ByteArray(size)
        image[510] = 0x55
        image[511] = 0xaa.toByte()
        image.fill(0x7b, 34 * sector, 67 * sector)
        val array = ByteArray(128 * 128)
        val entries = ByteBuffer.wrap(array).order(LITTLE_ENDIAN)
        fun entry(at: Int, name: String, first: Long, last: Long) {
            entries.putLong(at, 123L)
            entries.putLong(at + 16, first)
            entries.putLong(at + 32, first)
            entries.putLong(at + 40, last)
            name.toByteArray(Charsets.UTF_16LE).copyInto(array, at + 56)
        }
        entry(0, second, from, to)
        entry(256, "init_boot_a", 37, 38)
        val crc = CRC32().apply { update(array) }.value.toInt()
        for ((loc, index, pair) in listOf(Triple(1, 2, end), Triple(end, end - 32, 1))) {
            array.copyInto(image, index * sector)
            val bytes = ByteArray(sector)
            val hdr = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
            hdr.put("EFI PART".toByteArray())
            hdr.putInt(0x10000).putInt(92).putLong(0L)
            hdr.putLong(loc.toLong()).putLong(pair.toLong()).putLong(34).putLong(66)
            hdr.putLong(0L).putLong(1L).putLong(index.toLong()).putInt(128).putInt(128).putInt(crc)
            if (loc == 1) changeHeader(hdr)
            hdr.putInt(16, CRC32().apply { update(bytes, 0, 92) }.value.toInt())
            bytes.copyInto(image, loc * sector)
        }
        return image
    }

    private fun reject(bytes: ByteArray, declared: Long = size.toLong()) {
        assertThrows(IOException::class.java) {
            runBlocking {
                RecoveryGptProcessor(bytes.inputStream(), declared).copyVerified(ByteArrayOutputStream())
            }
        }
    }

    @Test fun preservesGapsOrderAndBothTablesWithShortReads() = runBlocking {
        val bytes = fixture()
        val short = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 9))
        }
        val out = ByteArrayOutputStream()
        val parts = mutableListOf<String>()
        RecoveryGptProcessor(short, size.toLong()).copyVerified(out) { p, _, _ -> parts.add(p.name) }
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals(listOf("init_boot_a", "vendor_boot_b"), parts)
        assertEquals(parts, RecoveryGptProcessor(bytes.inputStream(), size.toLong()).inspect().map { it.name })
    }

    @Test fun rejectsOverflowAndMisplacedTablesBeforeAllocation() {
        reject(fixture { it.putInt(84, Int.MAX_VALUE) })
        reject(fixture { it.putInt(80, Int.MAX_VALUE) })
        reject(fixture { it.putLong(72, Long.MAX_VALUE) })
        reject(fixture { it.putLong(72, 3) })
        reject(fixture { it.putLong(48, 67) })
        reject(fixture(), Long.MAX_VALUE)
    }

    @Test fun rejectsOverlapInvalidRangeOrAmbiguousNames() {
        reject(fixture(from = 38))
        reject(fixture(from = 49))
        reject(fixture(to = 67))
        reject(fixture(to = Long.MAX_VALUE))
        reject(fixture(second = "init_boot_a"))
        reject(fixture(second = "other"))
    }

    @Test fun rejectsTruncationTrailingDataAndCorruptionAtEitherEnd() {
        val bytes = fixture()
        for (at in listOf(510, sector + 16, 2 * sector, 67 * sector, 99 * sector + 8)) {
            reject(bytes.clone().apply { this[at] = (this[at] + 1).toByte() })
        }
        for (n in listOf(0, 512, 1025, sector * 37, sector * 63, size - 1, size + 1)) {
            reject(bytes.copyOf(n))
        }
    }

    @Test fun propagatesCancellationAndFailedWrites() {
        val bytes = fixture()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                RecoveryGptProcessor(bytes.inputStream(), size.toLong())
                    .copyVerified(ByteArrayOutputStream()) { _, _, _ -> throw CancellationException() }
            }
        }
        val full = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("Storage full")
        }
        assertThrows(IOException::class.java) {
            runBlocking { RecoveryGptProcessor(bytes.inputStream(), size.toLong()).copyVerified(full) }
        }
    }
}
