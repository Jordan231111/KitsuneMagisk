package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Attachment
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.State
import com.topjohnwu.magisk.core.utils.DataChannel
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryStorageTest {
    private class Drive(private val backing: RandomAccessFile? = null) : RecoveryStorage.Bulk {
        val image = ByteArray(2 * 1024 * 1024)
        var protected = false
        var sector = 512
        var shortData = false
        var large = false
        val lastSector = ByteArray(512)
        var wideReads = 0
        var corrupt = -1
        var writes = 0
        var flushes = 0
        var readyFailures = 0
        var readyChecks = 0
        var senseReads = 0
        val sense = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 6
            this[7] = 10
            this[12] = 0x29
        }
        var written = 0L
        var readBack = 0L
        private var tag = 0
        private var command = 0
        private var pending = 0
        private var position = 0L

        override fun send(data: ByteArray, start: Int, length: Int): Int {
            if (pending > 0) {
                assertEquals(0x2a, command)
                assertEquals(pending, length)
                if (backing == null) {
                    data.copyInto(image, Math.toIntExact(position), start, start + length)
                } else {
                    assertEquals(0, flushes)
                    assertEquals(written, position)
                    backing.seek(position)
                    backing.write(data, start, length)
                    written += length
                }
                writes++
                pending = 0
                return if (shortData) length - 1 else length
            }
            assertEquals(31, length)
            val cbw = ByteBuffer.wrap(data).order(LITTLE_ENDIAN)
            assertEquals(0x43425355, cbw.int)
            tag = cbw.int
            pending = cbw.int
            command = data[15].toInt() and 0xff
            if (command == 0x2a || command == 0x28) {
                val cdb = ByteBuffer.wrap(data)
                position = (cdb.getInt(17).toLong() and 0xffffffffL) * 512
                assertEquals(pending, cdb.getShort(22).toInt() * 512)
            }
            if (command == 0x88) {
                val cdb = ByteBuffer.wrap(data)
                assertTrue(large)
                assertEquals(0x100000000L, cdb.getLong(17))
                assertEquals(1, cdb.getInt(25))
                wideReads++
            }
            if (command == 0x35) {
                backing?.fd?.sync()
                flushes++
            }
            return length
        }

        override fun receive(data: ByteArray, start: Int, length: Int): Int {
            if (pending == 0) {
                assertEquals(13, length)
                ByteBuffer.wrap(data).order(LITTLE_ENDIAN).putInt(0x53425355)
                    .putInt(tag).putInt(0).put(0)
                if (command == 0) {
                    readyChecks++
                    if (readyFailures > 0) {
                        readyFailures--
                        data[12] = 1
                    }
                }
                if (corrupt >= 0) data[corrupt] = (data[corrupt].toInt() xor 1).toByte()
                return length
            }
            assertEquals(pending, length)
            when (command) {
                0x12 -> data[0] = 0
                3 -> {
                    assertEquals(18, length)
                    senseReads++
                    sense.copyInto(data, start)
                }
                0x1a -> {
                    data[0] = 3
                    if (protected) data[2] = 0x80.toByte()
                }
                0x25 -> {
                    val blocks = (backing?.length() ?: image.size.toLong()) / 512
                    ByteBuffer.wrap(data).putInt(if (large) -1 else (blocks - 1).toInt()).putInt(sector)
                }
                0x9e -> ByteBuffer.wrap(data).putLong(0x100000000L).putInt(sector)
                0x28 -> if (backing != null) {
                    if (flushes > 0) {
                        assertEquals(readBack, position)
                        readBack += length
                    }
                    backing.seek(position)
                    backing.readFully(data, start, length)
                } else if (large && position == (0x100000000L - 32) * 512) {
                    assertEquals(32 * 512, length)
                    data.fill(0, start, start + length)
                } else {
                    val at = Math.toIntExact(position)
                    image.copyInto(data, start, at, at + length)
                }
                0x88 -> lastSector.copyInto(data, start)
                else -> error("Unexpected command $command")
            }
            pending = 0
            return if (shortData) length - 1 else length
        }
    }

    companion object {
        // The integration test owns the directory. Never open a user-selected device or file for writing.
        internal suspend fun verifyScratchTransfer(directory: File, stage: RecoveryGptProcessor.Staged) {
            val media = File.createTempFile("scratch-media-", ".bin", directory)
            try {
                RandomAccessFile(media, "rw").use { file ->
                    file.setLength(stage.image.size)
                    val drive = Drive(file)
                    val connection = RecoveryStorageConnection(
                        Attachment("scratch", 1, 2), RecoveryStorage(drive)
                    ) { true }
                    val session = RecoveryUsbSession(true)
                    val targets = connection.targets()
                    val review = session.select(targets.single(), targets,
                        PatchFileClassifier.Type.RecoveryGpt, stage.image)!!
                    assertEquals(0, drive.writes)
                    assertTrue(session.transfer(review, stage.file, connection))
                    assertEquals(State.VERIFIED, session.state)
                    assertEquals(stage.image.size, drive.written)
                    assertEquals(stage.image.size, drive.readBack)
                    assertEquals(1, drive.flushes)
                    assertFalse(session.transfer(review, stage.file, connection))
                    println("Scratch transport wrote ${drive.written} bytes in ${drive.writes} commands, " +
                        "flushed once and verified ${drive.readBack} bytes")
                }
            } finally {
                assertTrue(media.delete())
            }
        }
    }

    @Test fun wholeAlignedTransferUsesIndependentReads() {
        val drive = Drive()
        val storage = RecoveryStorage(drive)
        assertEquals(4096L, storage.probe())
        assertEquals(0, drive.writes)
        val input = ByteArray(1024 * 1024 + 512) { (it * 37).toByte() }
        val output = ByteArray(input.size)
        assertEquals(input.size, storage.transfer(false, 512, input, input.size))
        storage.flush()
        assertEquals(1, drive.flushes)
        assertEquals(9, drive.writes)
        assertEquals(output.size, storage.transfer(true, 512, output, output.size))
        assertArrayEquals(input, output)
        assertEquals(0, drive.image[0].toInt())
        assertEquals(0, drive.image[input.size + 512].toInt())
        drive.large = true
        assertEquals(0x100000001L, storage.probe())
        assertEquals(1, drive.wideReads)
        drive.lastSector[56] = 1
        assertThrows(IOException::class.java) { storage.recheckMedium() }
        assertEquals(2, drive.wideReads)
    }

    @Test fun reviewedArchiveReachesBulkTransportOnlyForTheOriginalMedium() {
        val dir = kotlin.io.path.createTempDirectory("reviewed-recovery-").toFile()
        try {
            val disk = RecoveryGptProcessorTest().fixture(extraSectors = 1949)
            val zip = File(dir, "source.zip")
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("example/recovery_image.bin"))
                it.write(disk)
                it.closeEntry()
            }
            val first = File(dir, "first.bin").apply { writeBytes(ByteArray(511) { 42 }) }
            val second = File(dir, "second.bin").apply { writeBytes(ByteArray(2048) { 77 }) }
            val expected = disk.clone().apply {
                fill(0, 37 * 512, 39 * 512)
                first.readBytes().copyInto(this, 37 * 512)
                second.readBytes().copyInto(this, 45 * 512)
            }
            fun open() = DataChannel.File(zip.inputStream().channel)
            runBlocking {
                RecoveryGptProcessor.prepareArchiveIn(dir, ::open).use { prepared ->
                    val parts = mapOf(prepared.initPartition to first, prepared.vendorPartition to second)
                    RecoveryGptProcessor.stageArchiveIn(dir, prepared, parts, ::open).use { stage ->
                        assertArrayEquals(expected, stage.file.readBytes())
                        // Independent fixture, including the original partition tables and all padding.
                        assertEquals("819dae95576eb6538b25362e217a97b928054c7c8aec1ca4a9ff5e58e00cfda4",
                            stage.image.sha256)
                        for (swap in listOf(true, false)) {
                            val drive = Drive()
                            val connection = RecoveryStorageConnection(
                                Attachment("fixture", 1, 2), RecoveryStorage(drive)
                            ) { true }
                            val session = RecoveryUsbSession(true)
                            val targets = connection.targets()
                            val review = session.select(targets.single(), targets,
                                PatchFileClassifier.Type.RecoveryGpt, stage.image)!!
                            assertEquals(State.AWAITING_CONFIRMATION, session.state)
                            assertEquals(0, drive.writes)
                            if (swap) {
                                drive.image[drive.image.lastIndex] = 1
                                try {
                                    session.transfer(review, stage.file, connection)
                                    error("Expected media change")
                                } catch (e: IOException) {
                                    assertEquals("USB medium changed", e.message)
                                }
                                assertEquals(State.WRITE_FAILED, session.state)
                                assertEquals(0, drive.writes)
                                assertEquals(0, drive.flushes)
                            } else {
                                assertTrue(session.transfer(review, stage.file, connection))
                                assertEquals(State.VERIFIED, session.state)
                                assertEquals(1, drive.flushes)
                                assertArrayEquals(expected.copyOf(drive.image.size), drive.image)
                            }
                            assertFalse(session.transfer(review, stage.file, connection))
                        }
                    }
                }
            }
            assertEquals(setOf(zip, first, second), dir.listFiles()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun onlyInitialUnitAttentionCanRepeatTheReadyCheck() {
        for (code in listOf(0x28, 0x29)) {
            val drive = Drive().apply {
                readyFailures = 1
                sense[12] = code.toByte()
            }
            val storage = RecoveryStorage(drive)
            assertEquals(4096L, storage.probe())
            assertEquals(2, drive.readyChecks)
            assertEquals(1, drive.senseReads)
            // Even the same status after confirmation might mean a different card.
            drive.readyFailures = 1
            assertThrows(IOException::class.java) { storage.recheckMedium() }
            assertEquals(3, drive.readyChecks)
            assertEquals(1, drive.senseReads)
            assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 512) }
            assertEquals(0, drive.writes)
        }
    }

    @Test fun malformedUnrelatedOrRepeatedSenseCannotEnableWrites() {
        for ((offset, value) in listOf(0 to 0x71, 2 to 2, 7 to 5, 12 to 0x3a, 13 to 1, -1 to 0)) {
            val drive = Drive().apply {
                readyFailures = 2
                if (offset >= 0) sense[offset] = value.toByte()
            }
            val storage = RecoveryStorage(drive)
            assertThrows(IOException::class.java) { storage.probe() }
            assertEquals(if (offset == -1) 2 else 1, drive.readyChecks)
            assertEquals(1, drive.senseReads)
            assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 512) }
            assertEquals(0, drive.writes)
        }
    }

    @Test fun probeRejectsUnknownOrUnwritableStorage() {
        for (drive in listOf(Drive().apply { protected = true }, Drive().apply { sector = 4096 },
            Drive().apply { shortData = true })) {
            val storage = RecoveryStorage(drive)
            assertThrows(IOException::class.java) { storage.probe() }
            assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 512) }
            assertEquals(0, drive.writes)
        }
    }

    @Test fun changedCardsInvalidateThePreviewEvenWithoutUsbDetach() {
        for (change in listOf("mbr", "gpt", "first entry", "last entry", "backup entries", "backup header", "capacity")) {
            val drive = Drive()
            val storage = RecoveryStorage(drive)
            assertThrows(IOException::class.java) { storage.recheckMedium() }
            storage.probe()
            storage.recheckMedium()
            when (change) {
                "mbr" -> drive.image[440] = 1
                "gpt" -> drive.image[512 + 56] = 1
                "first entry" -> drive.image[2 * 512] = 1
                "last entry" -> drive.image[34 * 512 - 1] = 1
                "backup entries" -> drive.image[drive.image.size - 33 * 512] = 1
                "backup header" -> drive.image[drive.image.size - 512 + 56] = 1
                "capacity" -> drive.large = true
            }
            assertThrows(IOException::class.java) { storage.recheckMedium() }
            assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 512) }
            assertEquals(0, drive.writes)
        }
    }

    @Test fun invalidTransfersNeverStart() {
        val drive = Drive()
        val storage = RecoveryStorage(drive)
        storage.probe()
        for (offset in listOf(-512L, 1L, drive.image.size.toLong(), Long.MAX_VALUE - 511)) {
            assertThrows(IOException::class.java) { storage.transfer(false, offset, ByteArray(512), 512) }
        }
        assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 511) }
        assertEquals(0, drive.writes)
    }

    @Test fun failedStatusOrPartialWriteCannotBeReplayed() {
        for (index in listOf(-1, 0, 4, 8, 12)) {
            val drive = Drive()
            val storage = RecoveryStorage(drive)
            storage.probe()
            drive.corrupt = index
            drive.shortData = index == -1
            repeat(2) {
                assertThrows(IOException::class.java) { storage.transfer(false, 0, ByteArray(512), 512) }
            }
            assertEquals(1, drive.writes)
        }
    }
}
