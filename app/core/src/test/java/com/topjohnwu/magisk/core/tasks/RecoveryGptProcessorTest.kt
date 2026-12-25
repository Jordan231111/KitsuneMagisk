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
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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
        includeOther: Boolean = false,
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
        if (includeOther) entry(128, "other", 40, 42)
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

    @Test fun readOnlyInspectionRejectsInvalidBackupsAndLateInputFailures() {
        val good = fixture()
        val bad = good.copyOf().apply { this[lastIndex - sector + 1] = 0 }
        for (bytes in listOf(bad, good.copyOf(size - 1), good.copyOf(size + 1))) {
            assertThrows(IOException::class.java) {
                runBlocking { RecoveryGptProcessor(bytes.inputStream(), size.toLong()).inspect() }
            }
        }
        val cancelled = object : ByteArrayInputStream(good) {
            override fun read(): Int = throw kotlinx.coroutines.CancellationException("late cancellation")
        }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking { RecoveryGptProcessor(cancelled, size.toLong()).inspect() }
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

    private fun File.zipRecovery(bytes: ByteArray) {
        ZipOutputStream(outputStream()).use {
            it.putNextEntry(ZipEntry("folder/recovery_image.bin"))
            it.write(bytes)
            it.closeEntry()
        }
    }

    @Test fun imageOutputReplacesOnlyInitAndRejectsChangedReadback() = inDirectory { directory ->
        val original = fixture(includeOther = true)
        val raw = File(directory, "disk.bin").apply { writeBytes(original) }
        val zip = File(directory, "disk.zip").apply { zipRecovery(original) }
        val patch = File(directory, "patched.img").apply { writeText("test replacement") }
        for (source in listOf(raw, zip)) {
            fun open() = DataChannel.File(source.inputStream().channel)
            runBlocking {
                RecoveryGptProcessor.prepareArchiveIn(directory, ::open).use { disk ->
                    val out = ByteArrayOutputStream()
                    val image = RecoveryGptProcessor.writePatchedArchive(disk, patch, ::open, out) { _, _ -> }
                    val result = out.toByteArray()
                    val expected = original.clone()
                    expected.fill(0, 37 * sector, 39 * sector)
                    patch.readBytes().copyInto(expected, 37 * sector)
                    assertArrayEquals(expected, result)
                    RecoveryGptProcessor.verifyOutput(image, result.inputStream()) { _, _ -> }
                    for (offset in listOf(37 * sector, 40 * sector, 45 * sector, result.lastIndex - 495)) {
                        val changed = result.clone().apply { this[offset] = (this[offset] + 1).toByte() }
                        assertThrows(IOException::class.java) {
                            runBlocking { RecoveryGptProcessor.verifyOutput(image, changed.inputStream()) { _, _ -> } }
                        }
                    }
                    assertThrows(CancellationException::class.java) {
                        runBlocking {
                            RecoveryGptProcessor.writePatchedArchive(disk, patch, ::open, ByteArrayOutputStream()) { _, _ ->
                                throw CancellationException("interrupted")
                            }
                        }
                    }
                }
            }
        }
        assertArrayEquals(original, raw.readBytes())
    }

    @Test fun refusesKernelsAndMalformedInitRamdisks() = inDirectory { directory ->
        val file = File(directory, "init.img")
        val bytes = ByteBuffer.allocate(8192).order(LITTLE_ENDIAN)
        bytes.put("ANDROID!".toByteArray()).putInt(12, 4096).putInt(20, 1584).putInt(40, 4)
        file.writeBytes(bytes.array())
        RecoveryGptProcessor.checkInitBoot(file, 8192)
        assertThrows(IOException::class.java) { RecoveryGptProcessor.checkInitBoot(file, 8191) }
        for ((offset, value) in listOf(0 to 0, 8 to 1, 12 to 4097, 12 to 0, 20 to 0, 40 to 3)) {
            val bad = ByteBuffer.wrap(bytes.array().clone()).order(LITTLE_ENDIAN).putInt(offset, value)
            file.writeBytes(bad.array())
            assertThrows(IOException::class.java) { RecoveryGptProcessor.checkInitBoot(file, 8192) }
        }
    }

    @Test fun fullDiskChangesOnlyTheSelectedExtentAndSurvivesTransfer() = inDirectory { directory ->
        val path = System.getenv("KITSUNE_MOONSTONE_RECOVERY_ZIP")
        val source = path?.let(::File) ?: File(directory, "fixture.zip").apply {
            zipRecovery(fixture(includeOther = true))
        }
        fun open() = DataChannel.File(source.inputStream().channel)
        val output = File(directory, "rebuilt.bin")
        val replacement = File(directory, "replacement.img")
        runBlocking {
            RecoveryGptProcessor.prepareArchiveIn(directory, ::open).use { disk ->
                if (path != null) {
                    assertEquals(19_069_493_760L, disk.size)
                    assertEquals("31e3eab24ea3991efa7f930cc7297c9b2ab363c6be8abdbc3202a6fea6abb210", disk.sha256)
                    RecoveryGptProcessor.checkInitBoot(disk.initBoot, disk.initPartition.length)
                }
                // Deliberately inert data, never booted. Exercise padding as well as replacement.
                replacement.writeBytes(ByteArray(713) { (it and 255).toByte() })
                val image = output.outputStream().use { out ->
                    RecoveryGptProcessor.writePatchedArchive(disk, replacement, ::open, out) { _, _ -> }
                }
                output.inputStream().use { RecoveryGptProcessor.verifyOutput(image, it) { _, _ -> } }
                val expected = ByteArray(1024 * 1024)
                val actual = ByteArray(expected.size)
                val offset = disk.initPartition.offset
                val end = offset + disk.initPartition.length
                ZipFile(source).use { zip ->
                    val entry = zip.entries().asSequence().single { it.name.endsWith("recovery_image.bin") }
                    DataInputStream(zip.getInputStream(entry)).use { original ->
                        DataInputStream(output.inputStream()).use { rebuilt ->
                            var pos = 0L
                            while (pos < disk.size) {
                                val n = minOf(expected.size.toLong(), disk.size - pos).toInt()
                                original.readFully(expected, 0, n)
                                rebuilt.readFully(actual, 0, n)
                                for (index in maxOf(pos, offset) until minOf(pos + n, end)) {
                                    expected[(index - pos).toInt()] =
                                        if (index - offset < 713) (index - offset).toByte() else 0
                                }
                                check(expected.contentEquals(actual)) { "Unexpected change near $pos" }
                                pos += n
                            }
                            assertEquals(-1, original.read())
                            assertEquals(-1, rebuilt.read())
                        }
                    }
                }
                RecoveryGptProcessor.Staged(output, image).use { stage ->
                    RecoveryStorageTest.verifyScratchTransfer(directory, stage)
                }
                println("Recovery replacement and readback ${image.size} bytes, SHA-256 ${image.sha256}")
            }
        }
        assertTrue(!output.exists())
    }

    @Test fun archiveRoundTripMatchesAnIndependentZipReader() = inDirectory { directory ->
        val mica = System.getenv("KITSUNE_MICA_RECOVERY_ZIP")
        val source = if (mica == null) {
            File(directory, "fixture.zip").apply { zipRecovery(fixture(includeOther = true)) }
        } else File(mica)
        fun open() = DataChannel.File(source.inputStream().channel)
        fun digest(input: InputStream) = input.use {
            val sha = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
            }
            sha.digest().joinToString("") { b -> "%02x".format(b) }
        }
        val before = directory.listFiles()!!.toSet()
        val reference = ZipFile(source).use { zip ->
            val disk = zip.entries().asSequence().single { it.name.endsWith("recovery_image.bin") }
            if (mica != null) assertEquals(19_230_966_272L, disk.size)
            digest(zip.getInputStream(disk))
        }
        runBlocking {
            RecoveryGptProcessor.prepareArchiveIn(directory, ::open).use { inputs ->
                assertEquals(reference, inputs.sha256)
                if (mica != null) {
                    RecoveryGptProcessor.checkInitBoot(inputs.initBoot, inputs.initPartition.length)
                    assertEquals(8_388_608L, inputs.initBoot.length())
                    assertEquals("20fe3b6572a7b400ad6491c759d3baa3231cdd9961d43476ae64e7f43380329f",
                        digest(inputs.initBoot.inputStream()))
                    assertEquals("a400d6b0a542eb226443d8f82a6c4b26eafe9e212955c668631b4bb9962c8059",
                        digest(inputs.vendorBoot.inputStream()))
                }
                val unchanged = mapOf(inputs.initPartition to inputs.initBoot, inputs.vendorPartition to inputs.vendorBoot)
                var progress = 0L
                RecoveryGptProcessor.stageArchiveIn(directory, inputs, unchanged, ::open) { done, total ->
                    check(total == inputs.size && done in progress..total)
                    progress = done
                }.use { disk ->
                    assertEquals(inputs.size, progress)
                    assertEquals(reference, disk.image.sha256)
                    assertEquals(reference, digest(disk.file.inputStream()))
                    RecoveryStorageTest.verifyScratchTransfer(directory, disk)
                    println("Recovery round trip ${disk.file.length()} bytes, SHA-256 $reference")
                }
            }
        }
        assertEquals(before, directory.listFiles()!!.toSet())
    }

    private fun File.damageCentralCrc() {
        val bytes = readBytes()
        val data = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val central = data.getInt(bytes.size - 6)
        assertEquals(0x02014b50, data.getInt(central))
        data.putInt(central + 16, data.getInt(central + 16) xor 1)
        writeBytes(bytes)
    }

    @Test fun extractsOnlyTheTwoInputsInEitherPhysicalOrder() = inDirectory { directory ->
        val archive = File(directory, "source.zip")
        val sentinel = File(directory, "init_boot_a.img").apply { writeText("existing") }
        for (start in listOf(34, 45)) {
            val original = fixture(from = start.toLong(), to = start + 1L, includeOther = true)
            original.fill(11, 37 * sector, 39 * sector)
            original.fill(22, start * sector, (start + 2) * sector)
            archive.zipRecovery(original)
            val archiveBefore = archive.readBytes()
            val copied = ByteArrayOutputStream()
            val observed = MessageDigest.getInstance("SHA-256")
            val expected = MessageDigest.getInstance("SHA-256").digest(original)
            var closed = false
            val prepared = runBlocking {
                RecoveryGptProcessor.prepareArchiveIn(directory, {
                    object : DataChannel.File(archive.inputStream().channel) {
                        override fun close() {
                            super.close()
                            closed = true
                        }
                    }
                }, copied, observed) { n, total ->
                    if (n == total) assertTrue("Reported completion before source close", closed)
                }
            }
            prepared.use {
                assertTrue(closed)
                assertArrayEquals(original, copied.toByteArray())
                assertArrayEquals(expected, observed.digest())
                assertEquals(expected.joinToString("") { b -> "%02x".format(b) }, it.sha256)
                assertEquals(original.size.toLong(), it.size)
                assertArrayEquals(ByteArray(2 * sector) { 11 }, it.initBoot.readBytes())
                assertArrayEquals(ByteArray(2 * sector) { 22 }, it.vendorBoot.readBytes())
                assertEquals(setOf(archive, sentinel, it.initBoot, it.vendorBoot), directory.listFiles()!!.toSet())
            }
            prepared.initBoot.writeText("different owner")
            prepared.close()
            assertEquals("different owner", prepared.initBoot.readText())
            assertTrue(prepared.initBoot.delete())
            assertEquals(setOf(archive, sentinel), directory.listFiles()!!.toSet())
            assertArrayEquals(archiveBefore, archive.readBytes())
            assertEquals("existing", sentinel.readText())
        }
    }

    @Test fun sameLayoutChangesCannotBeHiddenByAReplacement() = inDirectory { directory ->
        val bytes = fixture()
        val archive = File(directory, "source.zip").apply { zipRecovery(bytes) }
        val replacement = File(directory, "new.img").apply { writeText("replacement") }
        fun open() = DataChannel.File(archive.inputStream().channel)
        val prepared = runBlocking { RecoveryGptProcessor.prepareArchiveIn(directory, ::open) }
        prepared.use {
            val replacements = mapOf(prepared.initPartition to replacement)
            for (offset in listOf(37 * sector, 40 * sector, 46 * sector)) {
                // Recreate a valid ZIP and CRC with a change in the replaced extent, a gap or the other input.
                archive.zipRecovery(bytes.clone().apply { this[offset] = 0 })
                val failure = assertThrows(IOException::class.java) {
                    runBlocking {
                        RecoveryGptProcessor.stageArchiveIn(directory, prepared, replacements, ::open) { n, total ->
                            assertTrue(n < total)
                        }
                    }
                }
                assertEquals("Recovery source changed", failure.message)
                assertEquals(setOf(archive, replacement, prepared.initBoot, prepared.vendorBoot),
                    directory.listFiles()!!.toSet())
            }
            archive.zipRecovery(bytes)
            runBlocking {
                RecoveryGptProcessor.stageArchiveIn(directory, prepared, replacements, ::open).use { staged ->
                    assertEquals(bytes.size.toLong(), staged.file.length())
                }
            }
        }
        assertEquals("replacement", replacement.readText())
        assertEquals(setOf(archive, replacement), directory.listFiles()!!.toSet())
    }

    @Test fun onlyPreparedTargetsCanBeReplacedAndFailedCloseCanRetry() = inDirectory { directory ->
        val input = File(directory, "input.bin").apply { writeBytes(fixture(includeOther = true)) }
        fun open() = DataChannel.File(input.inputStream().channel)
        val prepared = runBlocking { RecoveryGptProcessor.prepareArchiveIn(directory, ::open) }
        val other = RecoveryGptProcessor.Partition("other", 40L * sector, 3L * sector)
        fun rejectTarget(target: RecoveryGptProcessor.Partition) {
            assertThrows(IOException::class.java) {
                runBlocking {
                    RecoveryGptProcessor.stageArchiveIn(directory, prepared, mapOf(target to prepared.initBoot),
                        { error("Rejected selection reopened the source") })
                }
            }
        }
        rejectTarget(other)
        rejectTarget(prepared.vendorPartition.copy(offset = other.offset))
        // Simulate one undeletable path. Its sibling still has to be removed.
        assertTrue(prepared.initBoot.delete())
        assertTrue(prepared.initBoot.mkdir())
        val blocker = File(prepared.initBoot, "retain").apply { writeText("owned elsewhere") }
        assertThrows(IOException::class.java) { prepared.close() }
        assertTrue(!prepared.vendorBoot.exists())
        assertEquals("owned elsewhere", blocker.readText())
        rejectTarget(prepared.initPartition)
        prepared.vendorBoot.writeText("different owner")
        assertTrue(blocker.delete())
        prepared.close()
        assertTrue(!prepared.initBoot.exists())
        assertEquals("different owner", prepared.vendorBoot.readText())
    }

    @Test fun preparationWithholdsInputsOnBackupCrcAndCloseFailures() = inDirectory { directory ->
        val source = File(directory, "source.zip")
        fun reject(failClose: Boolean = false): IOException {
            val before = source.readBytes()
            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    RecoveryGptProcessor.prepareArchiveIn(directory, {
                        object : DataChannel.File(source.inputStream().channel) {
                            override fun close() {
                                super.close()
                                if (failClose) throw IOException("late source close")
                            }
                        }
                    }) { n, total -> assertTrue(n < total) }
                }
            }
            assertArrayEquals(before, source.readBytes())
            assertEquals(listOf(source), directory.listFiles()!!.toList())
            return failure
        }
        source.zipRecovery(fixture())
        assertEquals("late source close", reject(failClose = true).message)
        source.damageCentralCrc()
        assertTrue(reject().message.orEmpty().contains("CRC"))
        source.zipRecovery(fixture().apply { this[67 * sector] = 0 })
        assertTrue(reject().message.orEmpty().contains("backup"))
        source.zipRecovery(fixture().apply { this[end * sector + 16] = (this[end * sector + 16] + 1).toByte() })
        reject()
    }

    @Test fun incompleteOrCancelledPreparationReleasesOnlyItsOwnFiles() = inDirectory { directory ->
        val bytes = fixture()
        val archive = File(directory, "source.bin").apply { writeBytes(bytes) }
        val sentinel = File(directory, "sentinel").apply { writeText("retain") }
        fun prepare(dir: File = directory, progress: (Long, Long) -> Unit = { _, _ -> }) = runBlocking {
            RecoveryGptProcessor.prepareArchiveIn(dir, { DataChannel.File(archive.inputStream().channel) },
                onProgress = progress)
        }
        val small = object : File(directory.path) {
            override fun getUsableSpace() = 6L * sector - 1
        }
        assertThrows(IOException::class.java) { prepare(small) }
        assertThrows(CancellationException::class.java) {
            prepare { n, _ -> if (n >= 39L * sector) throw CancellationException() }
        }
        val failure = assertThrows(IOException::class.java) {
            prepare { n, total ->
                assertTrue(n < total)
                if (n == 39L * sector) {
                    // A successful source read cannot compensate for a truncated private file.
                    val partial = directory.listFiles()!!.single { it.length() == 2L * sector }
                    partial.outputStream().close()
                }
            }
        }
        assertEquals("Incomplete recovery inputs", failure.message)
        assertArrayEquals(bytes, archive.readBytes())
        assertEquals("retain", sentinel.readText())
        assertEquals(setOf(archive, sentinel), directory.listFiles()!!.toSet())
    }

    @Test fun reconstructsDeflatedImageWithoutChangingGapsOrTables() = inDirectory { directory ->
        val original = fixture(to = 1080, extraSectors = 1024)
        val archive = File(directory, "source.zip")
        archive.zipRecovery(original)
        val before = archive.readBytes()
        val first = File(directory, "first.img").apply { writeBytes(ByteArray(2 * sector) { 4 }) }
        val second = File(directory, "second.img").apply { writeBytes(ByteArray(262151) { 8 }) }
        val progress = mutableListOf<Long>()
        val output = runBlocking {
            val parts = RecoveryGptProcessor(original.inputStream(), original.size.toLong()).inspect()
            val replacements = mapOf(parts[1] to second, parts[0] to first)
            fun open() = DataChannel.File(archive.inputStream().channel)
            RecoveryGptProcessor.prepareArchiveIn(directory, ::open).use { prepared ->
                RecoveryGptProcessor.stageArchiveIn(directory, prepared, replacements, ::open) { n, total ->
                    assertEquals(original.size.toLong(), total)
                    progress.add(n)
                }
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

    @Test fun sameLengthReplacementChangedDuringStagingIsNeverPublished() = inDirectory { directory ->
        val bytes = fixture()
        val archive = File(directory, "source.zip").apply { zipRecovery(bytes) }
        val replacement = File(directory, "new.img").apply { writeText("original") }
        var changed = false
        var complete = false
        fun open() = DataChannel.File(archive.inputStream().channel)
        val failure = assertThrows(IOException::class.java) {
            runBlocking {
                RecoveryGptProcessor.prepareArchiveIn(directory, ::open).use { prepared ->
                    val targets = mapOf(prepared.vendorPartition to replacement)
                    RecoveryGptProcessor.stageArchiveIn(directory, prepared, targets, ::open) { n, total ->
                        if (!changed) {
                            replacement.writeText("modified")
                            changed = true
                        }
                        if (n == total) complete = true
                    }.close()
                }
            }
        }
        assertTrue(failure.message.orEmpty().contains("replacement content changed"))
        assertTrue(changed && !complete)
        assertEquals("modified", replacement.readText())
        assertEquals(setOf(archive, replacement), directory.listFiles()!!.toSet())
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
        fun rejectArchive(prepared: RecoveryGptProcessor.Prepared, failClose: Boolean): IOException {
            val before = archive.readBytes()
            var written = 0L
            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    RecoveryGptProcessor.stageArchiveIn(directory, prepared, mapOf(part to replacement), {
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
        inDirectory { privateDir ->
            runBlocking {
                RecoveryGptProcessor.prepareArchiveIn(privateDir, { DataChannel.File(archive.inputStream().channel) })
            }.use { prepared ->
                assertEquals("closing channel", rejectArchive(prepared, true).message)
                // Change only the central directory CRC. The GPT inside must still be valid.
                archive.damageCentralCrc()
                assertTrue(rejectArchive(prepared, false).message.orEmpty().contains("CRC"))
            }
            assertTrue(privateDir.list()!!.isEmpty())
        }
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
