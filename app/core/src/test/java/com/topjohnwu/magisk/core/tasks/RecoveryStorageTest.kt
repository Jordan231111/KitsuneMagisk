package com.topjohnwu.magisk.core.tasks

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RecoveryStorageTest {
    private class Drive : RecoveryStorage.Bulk {
        val image = ByteArray(2 * 1024 * 1024)
        var protected = false
        var sector = 512
        var shortData = false
        var large = false
        var corrupt = -1
        var writes = 0
        var flushes = 0
        private var tag = 0
        private var command = 0
        private var pending = 0
        private var position = 0

        override fun send(data: ByteArray, start: Int, length: Int): Int {
            if (pending > 0) {
                assertEquals(0x2a, command)
                assertEquals(pending, length)
                data.copyInto(image, position, start, start + length)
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
                position = cdb.getInt(17) * 512
                assertEquals(pending, cdb.getShort(22).toInt() * 512)
            }
            if (command == 0x35) flushes++
            return length
        }

        override fun receive(data: ByteArray, start: Int, length: Int): Int {
            if (pending == 0) {
                assertEquals(13, length)
                ByteBuffer.wrap(data).order(LITTLE_ENDIAN).putInt(0x53425355)
                    .putInt(tag).putInt(0).put(0)
                if (corrupt >= 0) data[corrupt] = (data[corrupt].toInt() xor 1).toByte()
                return length
            }
            assertEquals(pending, length)
            when (command) {
                0x12 -> data[0] = 0
                0x1a -> {
                    data[0] = 3
                    if (protected) data[2] = 0x80.toByte()
                }
                0x25 -> ByteBuffer.wrap(data).putInt(if (large) -1 else image.size / 512 - 1).putInt(sector)
                0x9e -> ByteBuffer.wrap(data).putLong(0x100000000L).putInt(sector)
                0x28 -> image.copyInto(data, start, position, position + length)
                else -> error("Unexpected command $command")
            }
            pending = 0
            return if (shortData) length - 1 else length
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
        for (change in listOf("mbr", "gpt", "first entry", "last entry", "capacity")) {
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
