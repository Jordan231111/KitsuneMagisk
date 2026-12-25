package com.topjohnwu.magisk.core.tasks

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

/** One claimed, single-LUN mass-storage interface. Never retry a failed write. */
internal class RecoveryStorage(private val bulk: Bulk) {
    interface Bulk {
        fun send(data: ByteArray, start: Int, length: Int): Int
        fun receive(data: ByteArray, start: Int, length: Int): Int
    }

    private var nextTag = 1
    private val command = ByteBuffer.allocate(31).order(LITTLE_ENDIAN)
    private val response = ByteBuffer.allocate(13).order(LITTLE_ENDIAN)
    private var capacity = 0L
    private var preview: ByteArray? = null
    private var failed = false

    private fun verify(valid: Boolean, reason: String) {
        if (!valid) throw IOException(reason)
    }

    private fun exchange(
        cdb: ByteArray,
        input: Boolean = false,
        bytes: ByteArray = EMPTY,
        offset: Int = 0,
        length: Int = bytes.size,
        initialReady: Boolean = false
    ): Boolean {
        verify(!failed, "USB operation already failed")
        failed = true
        val tag = nextTag++
        command.array().fill(0)
        command.clear()
        command.putInt(0x43425355).putInt(tag).putInt(length)
        command.put(if (input) 0x80.toByte() else 0)
        command.put(0).put(cdb.size.toByte()).put(cdb)
        verify(bulk.send(command.array(), 0, 31) == 31, "Incomplete USB command")
        if (length != 0) {
            val transferred = if (input) bulk.receive(bytes, offset, length)
                else bulk.send(bytes, offset, length)
            verify(transferred == length, "Incomplete USB data transfer")
        }
        response.clear()
        verify(bulk.receive(response.array(), 0, 13) == 13, "Incomplete USB status")
        verify(response.int == 0x53425355 && response.int == tag, "Unexpected USB status")
        verify(response.int == 0, "Incomplete USB command")
        val status = response.get().toInt()
        // Only the very first TEST UNIT READY may lead to REQUEST SENSE.
        // Never recover a phase error, short transfer, write, sync or media recheck.
        verify(status == 0 || (initialReady && status == 1), "USB drive rejected the operation")
        failed = false
        return status == 0
    }

    /** Return capacity only when the medium is ready, readable and write-enabled. */
    fun probe(): Long {
        val initial = preview == null
        capacity = 0
        preview = null
        val inquiry = ByteArray(36)
        exchange(byteArrayOf(0x12, 0, 0, 0, 36, 0), true, inquiry)
        verify(inquiry[0].toInt() == 0, "Unsupported USB storage device")
        if (!exchange(ByteArray(6), initialReady = initial)) {
            // A newly configured device can report one pending Unit Attention.
            // Only accept current fixed-format sense for medium-ready or reset.
            val sense = ByteArray(18)
            exchange(byteArrayOf(3, 0, 0, 0, 18, 0), true, sense)
            failed = true
            verify(sense[0].toInt() and 0x7f == 0x70 && sense[2].toInt() and 0xf == 6 &&
                sense[7].toInt() and 0xff >= 6 && sense[12].toInt() in 0x28..0x29 &&
                sense[13].toInt() == 0, "USB drive is not ready")
            failed = false
            exchange(ByteArray(6))
        }
        val mode = ByteArray(4)
        exchange(byteArrayOf(0x1a, 8, 0x3f, 0, 4, 0), true, mode)
        verify(mode[0].toInt() and 0xff >= 3 && mode[2].toInt() and 0x80 == 0,
            "Cannot confirm writable USB media")
        val buffer = ByteBuffer.allocate(8)
        exchange(ByteArray(10).also { it[0] = 0x25 }, true, buffer.array())
        val last = buffer.int.toLong() and 0xffffffffL
        val blocks = if (last != 0xffffffffL) {
            verify(buffer.int == 512, "Unsupported USB sector size")
            last + 1
        } else {
            val wide = ByteBuffer.allocate(32)
            val cdb = ByteBuffer.allocate(16).put(0, 0x9e.toByte()).put(1, 0x10).putInt(10, 32)
            exchange(cdb.array(), true, wide.array())
            val end = wide.long
            verify(end in 1 until Long.MAX_VALUE / 512 && wide.int == 512, "Invalid USB geometry")
            end + 1
        }
        verify(blocks >= 68, "USB storage is too small")
        // A card reader can stay attached while its medium changes. Bind the
        // preview to the usual 128-entry GPT regions at both ends. A card
        // with an identical primary table can have a different backup.
        // Keep each read within the Android 6 USB transfer limit.
        val fingerprint = MessageDigest.getInstance("SHA-256")
        fingerprint.update(inquiry)
        for ((start, count) in listOf(0L to 2, 2L to 32, blocks - 33 to 32, blocks - 1 to 1)) {
            val data = ByteArray(count * 512)
            exchange(commandFor(true, start, count), true, data)
            fingerprint.update(data)
        }
        preview = fingerprint.digest()
        capacity = blocks * 512
        return blocks
    }

    fun recheckMedium() {
        val before = preview ?: throw IOException("USB medium was not reviewed")
        val size = capacity
        probe()
        if (size != capacity || !before.contentEquals(preview)) {
            failed = true
            capacity = 0
            preview = null
            throw IOException("USB medium changed")
        }
    }

    fun flush() {
        exchange(ByteArray(10).also { it[0] = 0x35 })
    }

    private fun commandFor(input: Boolean, lba: Long, blocks: Int): ByteArray =
        if (lba + blocks <= 0x100000000L) {
            ByteBuffer.allocate(10).put(0, if (input) 0x28 else 0x2a)
                .putInt(2, lba.toInt()).putShort(7, blocks.toShort()).array()
        } else {
            ByteBuffer.allocate(16).put(0, if (input) 0x88.toByte() else 0x8a.toByte())
                .putLong(2, lba).putInt(10, blocks).array()
        }

    fun transfer(input: Boolean, offset: Long, data: ByteArray, length: Int): Int {
        verify(length in 1..data.size && length % 512 == 0 &&
            offset >= 0 && offset % 512 == 0L && offset <= capacity - length, "Invalid USB transfer range")
        var pos = 0
        while (pos < length) {
            val count = minOf(length - pos, 128 * 1024)
            val lba = (offset + pos) / 512
            val blocks = count / 512
            exchange(commandFor(input, lba, blocks), input, data, pos, count)
            pos += count
        }
        return pos
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
