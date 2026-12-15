package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.utils.DataChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RecoveryGptProcessorTest {
    private val sector = 512
    private val end = 99
    private val size = (end + 1) * sector

    internal fun fixture(
        second: String = "vendor_boot_b",
        from: Long = 45,
        to: Long = 48,
        extraSectors: Int = 0,
        changeHeader: (ByteBuffer) -> Unit = {}
    ): ByteArray {
        val end = this.end + extraSectors
        val image = ByteArray((end + 1) * sector)
        image[510] = 0x55
        image[511] = 0xaa.toByte()
        image.fill(0x7b, 34 * sector, (end - 32) * sector)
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
            hdr.putLong(loc.toLong()).putLong(pair.toLong()).putLong(34).putLong(end - 33L)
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

    private fun inDirectory(test: (File) -> Unit) {
        val directory = kotlin.io.path.createTempDirectory("recovery-test").toFile()
        try {
            test(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun reconstructsDeflatedImageWithoutChangingGapsOrTables() = inDirectory { directory ->
        val original = fixture(to = 1080, extraSectors = 1024)
        val archive = File(directory, "source.zip")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("folder/recovery_image.bin"))
            it.write(original)
            it.closeEntry()
        }
        val before = archive.readBytes()
        val first = File(directory, "first.img").apply { writeBytes(ByteArray(2 * sector) { 4 }) }
        val second = File(directory, "second.img").apply { writeBytes(ByteArray(262151) { 8 }) }
        val progress = mutableListOf<Long>()
        val output = runBlocking {
            val parts = RecoveryGptProcessor(original.inputStream(), original.size.toLong()).inspect()
            val replacements = mapOf(parts[1] to second, parts[0] to first)
            RecoveryGptProcessor.stageArchiveIn(directory, replacements, {
                DataChannel.File(archive.inputStream().channel)
            }) { n, total ->
                assertEquals(original.size.toLong(), total)
                progress.add(n)
            }
        }
        val expected = original.clone()
        first.readBytes().copyInto(expected, 37 * sector)
        expected.fill(0, 45 * sector, 1081 * sector)
        second.readBytes().copyInto(expected, 45 * sector)
        output.use { staged ->
            assertArrayEquals(expected, staged.file.readBytes())
            assertEquals(expected.size.toLong(), staged.image.size)
            val digest = MessageDigest.getInstance("SHA-256").digest(expected)
            assertEquals(digest.joinToString("") { "%02x".format(it) }, staged.image.sha256)
        }
        assertTrue(!output.file.exists())
        output.file.writeText("different owner")
        output.close()
        assertEquals("different owner", output.file.readText())
        assertArrayEquals(before, archive.readBytes())
        assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
        assertTrue(progress.any { it in (45L * sector + 1) until 1081L * sector })
        assertEquals(original.size.toLong(), progress.last())
    }

    @Test fun failingInputCloseDiscardsTheStageAndWithholdsCompletion() = inDirectory { directory ->
        val bytes = fixture()
        val part = runBlocking { RecoveryGptProcessor(bytes.inputStream(), size.toLong()).inspect().first() }
        val replacement = File(directory, "part.img").apply { writeText("original") }
        val source = object : ByteArrayInputStream(bytes) {
            override fun close() {
                super.close()
                throw IOException("closing input")
            }
        }
        val failure = assertThrows(IOException::class.java) {
            runBlocking {
                RecoveryGptProcessor(source, size.toLong()).stageIn(directory, mapOf(part to replacement)) { n, total ->
                    assertTrue(n < total)
                }
            }
        }
        assertEquals("closing input", failure.message)
        assertEquals(listOf(replacement), directory.listFiles()!!.toList())
        assertEquals("original", replacement.readText())
    }

    @Test fun outerCloseAndBadZipChecksumCannotPublishStagedOutput() = inDirectory { directory ->
        val bytes = fixture()
        val part = runBlocking { RecoveryGptProcessor(bytes.inputStream(), size.toLong()).inspect().first() }
        val replacement = File(directory, "part.img").apply { writeText("original") }
        val archive = File(directory, "source.zip")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("recovery_image.bin"))
            it.write(bytes)
            it.closeEntry()
        }
        fun rejectArchive(failClose: Boolean): IOException {
            val before = archive.readBytes()
            var written = 0L
            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    RecoveryGptProcessor.stageArchiveIn(directory, mapOf(part to replacement), {
                        object : DataChannel.File(archive.inputStream().channel) {
                            override fun close() {
                                super.close()
                                if (failClose) throw IOException("closing channel")
                            }
                        }
                    }) { n, total ->
                        assertTrue(n < total)
                        written = n
                    }
                }
            }
            assertTrue(written >= part.offset + part.length)
            assertArrayEquals(before, archive.readBytes())
            assertEquals("original", replacement.readText())
            assertEquals(setOf(archive, replacement), directory.listFiles()!!.toSet())
            return failure
        }
        assertEquals("closing channel", rejectArchive(true).message)

        // Change only the central directory CRC. The GPT inside must still be valid.
        val zip = archive.readBytes()
        val data = ByteBuffer.wrap(zip).order(LITTLE_ENDIAN)
        val central = data.getInt(zip.size - 6)
        assertEquals(0x02014b50, data.getInt(central))
        data.putInt(central + 16, data.getInt(central + 16) xor 1)
        archive.writeBytes(zip)
        assertTrue(rejectArchive(false).message.orEmpty().contains("CRC"))
    }

    @Test fun rejectsChangedExtentsAndInvalidReplacementSizes() = inDirectory { directory ->
        val bytes = fixture()
        fun reader() = RecoveryGptProcessor(bytes.inputStream(), size.toLong())
        val target = runBlocking { reader().inspect().first() }
        val file = File(directory, "existing.img")
        for (length in listOf(0, target.length.toInt() + 1)) {
            file.writeBytes(ByteArray(length))
            assertThrows(IOException::class.java) {
                runBlocking { reader().stageIn(directory, mapOf(target to file)) }
            }
        }
        file.writeText("unchanged")
        for (wrong in listOf(target.copy(name = "missing"), target.copy(offset = 0L),
            target.copy(length = 512L))) {
            assertThrows(IOException::class.java) {
                runBlocking { reader().stageIn(directory, mapOf(wrong to file)) }
            }
        }
        assertEquals("unchanged", file.readText())
        assertEquals(listOf(file), directory.listFiles()!!.toList())
    }

    @Test fun lateFailuresAndCancellationLeaveOnlyTheOriginalFiles() = inDirectory { directory ->
        val source = fixture()
        val file = File(directory, "replacement.img").apply { writeText("original") }
        val target = runBlocking { RecoveryGptProcessor(source.inputStream(), size.toLong()).inspect().last() }
        fun stage(bytes: ByteArray, progress: (Long, Long) -> Unit = { _, _ -> }) = runBlocking {
            RecoveryGptProcessor(bytes.inputStream(), size.toLong())
                .stageIn(directory, mapOf(target to file), progress)
        }
        val damaged = source.clone().apply { this[67 * sector] = 0 }
        for (bytes in listOf(damaged, source.copyOf(size - 1), source.copyOf(size + 1))) {
            assertThrows(IOException::class.java) {
                stage(bytes) { n, total -> assertTrue(n < total) }
            }
        }
        assertThrows(CancellationException::class.java) {
            stage(source) { n, _ -> if (n >= target.offset) throw CancellationException() }
        }
        assertThrows(IOException::class.java) {
            stage(source) { n, _ -> if (n == target.offset) file.writeText("x") }
        }
        assertEquals(listOf(file), directory.listFiles()!!.toList())
        file.writeText("retry")
        val expected = source.clone()
        expected.fill(0, 45 * sector, 49 * sector)
        "retry".toByteArray().copyInto(expected, 45 * sector)
        stage(source).use { assertArrayEquals(expected, it.file.readBytes()) }
        assertEquals(listOf(file), directory.listFiles()!!.toList())
        assertEquals("retry", file.readText())
    }
}
