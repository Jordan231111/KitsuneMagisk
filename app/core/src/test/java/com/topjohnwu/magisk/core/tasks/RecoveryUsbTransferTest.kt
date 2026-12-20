package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Attachment
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Image
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.State
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Target
import com.topjohnwu.magisk.update.UpdateMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class RecoveryUsbTransferTest {
    private val bytes = RecoveryGptProcessorTest().fixture(extraSectors = 1949)
    private val staged = File.createTempFile("recovery-test", ".bin").apply { writeBytes(bytes) }
    private val image = Image(bytes.size.toLong(), UpdateMetadata.toHex(
        MessageDigest.getInstance("SHA-256").digest(bytes)
    ))
    private val target = Target(
        Attachment("test", 1, 2), hasPermission = true, storageInterfaces = 1, logicalUnits = 1,
        writable = true, readable = true, blockSize = 512, blockCount = image.size / 512 + 1
    )
    private val session = RecoveryUsbSession(true)
    private fun select() = session.select(target, listOf(target), PatchFileClassifier.Type.RecoveryGpt, image)!!

    @After fun cleanup() { staged.delete() }

    private open inner class MemoryDrive : RecoveryUsbConnection {
        override val attachment = target.attachment
        var attached = true
        val data = ByteArray(bytes.size + 512) { 42 }
        var written = 0
        var read = 0
        var synced = false
        override fun targets() = if (attached) listOf(target) else emptyList()

        override fun write(offset: Long, buffer: ByteArray, length: Int): Int {
            assertFalse(synced)
            assertEquals(written.toLong(), offset)
            buffer.copyInto(data, written, 0, length)
            written += length
            return length
        }

        override fun flush() {
            assertEquals(bytes.size, written)
            synced = true
        }

        override fun read(offset: Long, buffer: ByteArray, length: Int): Int {
            assertTrue(synced)
            assertEquals(read.toLong(), offset)
            data.copyInto(buffer, 0, read, read + length)
            read += length
            return length
        }
    }

    @Test fun flushesAndReadsTheWholeImageExactlyOnce() = runBlocking {
        val drive = MemoryDrive()
        val review = select()
        val totals = mutableMapOf<State, Long>()
        assertTrue(session.transfer(review, staged, drive) { state, done, size ->
            assertEquals(image.size, size)
            assertTrue(done > (totals[state] ?: 0L))
            totals[state] = done
        })
        assertEquals(mapOf(State.WRITING to image.size, State.VERIFYING to image.size), totals)
        assertEquals(State.VERIFIED, session.state)
        assertArrayEquals(bytes, drive.data.copyOf(bytes.size))
        assertEquals(42, drive.data.last().toInt())
        assertEquals(bytes.size, drive.read)
        assertFalse(session.transfer(review, staged, drive))
        assertEquals(bytes.size, drive.written)
    }

    @Test fun evenMatchingDigestsCannotAuthorizeMalformedDisks() = runBlocking {
        val drive = MemoryDrive()
        for (offset in listOf(510, 512, bytes.size - 512)) {
            val bad = bytes.copyOf().apply { this[offset] = 0 }
            staged.writeBytes(bad)
            val hash = UpdateMetadata.toHex(MessageDigest.getInstance("SHA-256").digest(bad))
            val review = session.select(target, listOf(target), PatchFileClassifier.Type.RecoveryGpt,
                Image(bad.size.toLong(), hash))!!
            assertFalse(session.transfer(review, staged, drive))
            assertEquals(State.INVALID_IMAGE, session.state)
            assertEquals(0, drive.written)
        }
    }

    @Test fun staleOrModifiedSelectionCannotWrite() = runBlocking {
        val drive = MemoryDrive()
        val old = select()
        val current = select()
        assertFalse(session.transfer(old, staged, drive))
        assertEquals(State.AWAITING_CONFIRMATION, session.state)
        staged.writeBytes(bytes.copyOf().apply { this[lastIndex] = 42 })
        assertFalse(session.transfer(current, staged, drive))
        assertEquals(State.INVALID_IMAGE, session.state)
        staged.writeBytes(bytes.copyOf(bytes.size - 512))
        assertFalse(session.transfer(select(), staged, drive))
        assertEquals(0, drive.written)
        assertFalse(drive.synced)
    }

    @Test fun heldConnectionCannotTargetAnIdenticalReplacement() = runBlocking {
        val wrong = object : MemoryDrive() {
            override val attachment = Attachment("test", 1, 2)
        }
        assertFalse(session.transfer(select(), staged, wrong))
        assertEquals(State.TARGET_CHANGED, session.state)
        assertEquals(0, wrong.written)
    }

    @Test fun shortWritesAndFailedSyncAreTerminal() {
        val short = object : MemoryDrive() {
            override fun write(offset: Long, buffer: ByteArray, length: Int) =
                super.write(offset, buffer, length - 512)
        }
        val failedSync = object : MemoryDrive() {
            override fun flush() = throw IOException("sync failed")
        }
        for (drive in listOf(short, failedSync)) {
            val review = select()
            assertThrows(IOException::class.java) { runBlocking { session.transfer(review, staged, drive) } }
            assertEquals(State.WRITE_FAILED, session.state)
            assertEquals(0, drive.read)
            assertFalse(runBlocking { session.transfer(review, staged, drive) })
        }
    }

    @Test fun rejectsShortAndCorruptReadback() {
        val corrupt = object : MemoryDrive() {
            override fun flush() {
                super.flush()
                data[bytes.lastIndex] = 42
            }
        }
        assertFalse(runBlocking { session.transfer(select(), staged, corrupt) })
        assertEquals(State.VERIFY_FAILED, session.state)
        val short = object : MemoryDrive() {
            override fun read(offset: Long, buffer: ByteArray, length: Int) = 0
        }
        assertThrows(IOException::class.java) { runBlocking { session.transfer(select(), staged, short) } }
        assertEquals(State.VERIFY_FAILED, session.state)
    }

    @Test fun disconnectStopsBeforeAnotherBlockAndCancellationPropagates() {
        val drive = MemoryDrive()
        assertFalse(runBlocking {
            session.transfer(select(), staged, drive) { _, _, _ -> drive.attached = false }
        })
        assertEquals(State.INTERRUPTED, session.state)
        assertTrue(drive.written in 1 until bytes.size)
        assertFalse(drive.synced)
        val cancelled = MemoryDrive()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val job = coroutineContext[Job]!!
                session.transfer(select(), staged, cancelled) { _, _, _ -> job.cancel() }
            }
        }
        assertEquals(State.INTERRUPTED, session.state)
        assertFalse(cancelled.synced)
    }
}
