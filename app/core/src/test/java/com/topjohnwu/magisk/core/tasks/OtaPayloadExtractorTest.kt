package com.topjohnwu.magisk.core.tasks

import chromeos_update_engine.DeltaArchiveManifest
import chromeos_update_engine.Extent
import chromeos_update_engine.InstallOperation
import chromeos_update_engine.PartitionInfo
import chromeos_update_engine.PartitionUpdate
import com.topjohnwu.magisk.core.utils.DataChannel
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class OtaPayloadExtractorTest {
    private val block = 4096
    private val first = ByteArray(block) { 12 }
    private val last = ByteArray(block) { 19 }
    private val expected = first + ByteArray(block) + last
    private val replace = InstallOperation(
        type = InstallOperation.Type.REPLACE, data_offset = 0, data_length = 2L * block,
        dst_extents = listOf(Extent(2, 1), Extent(0, 1))
    )
    private val zero = InstallOperation(type = InstallOperation.Type.ZERO, dst_extents = listOf(Extent(1, 1)))

    private fun extract(
        ops: List<InstallOperation>, bytes: ByteArray, failClose: Boolean = false,
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): ByteArray {
        val info = PartitionInfo(expected.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(expected).toByteString())
        val partition = PartitionUpdate("init_boot", new_partition_info = info, operations = ops)
        val manifest = DeltaArchiveManifest(block_size = block, partitions = listOf(partition)).encode()
        val src = File.createTempFile("payload", ".bin")
        val directory = kotlin.io.path.createTempDirectory("ota-test").toFile()
        val out = File(directory, "image.img")
        val original = "previous image".toByteArray()
        out.writeBytes(original)
        try {
            DataOutputStream(src.outputStream()).use {
                it.writeBytes("CrAU")
                it.writeLong(2)
                it.writeLong(manifest.size.toLong())
                it.writeInt(1)
                it.write(manifest)
                it.writeByte(0)
                it.write(bytes)
            }
            runBlocking {
                val reader = OtaPayloadExtractor(out, mutableListOf(), mutableListOf(), progress)
                reader.extract(object : DataChannel.File(src.inputStream().channel) {
                    override fun close() {
                        super.close()
                        if (failClose) throw IOException("Closing test input")
                    }
                })
            }
            return out.readBytes()
        } catch (e: Exception) {
            assertArrayEquals(original, out.readBytes())
            throw e
        } finally {
            src.delete()
            val remaining = directory.list()!!.toList()
            directory.deleteRecursively()
            assertEquals(listOf("image.img"), remaining)
        }
    }

    @Test
    fun writesDiscontiguousExtentsAndZerosBeforeHashing() {
        val fill = replace.copy(data_length = block.toLong(), dst_extents = listOf(Extent(1, 1)))
        assertArrayEquals(expected, extract(listOf(replace, fill, zero), last + first))
    }

    @Test
    fun countsPayloadBytesAcrossOperationsAndSkipsZeroFill() {
        val one = replace.copy(data_length = block.toLong(), dst_extents = listOf(Extent(0, 1)))
        val two = one.copy(data_offset = block.toLong(), dst_extents = listOf(Extent(2, 1)))
        val reads = mutableListOf<Pair<Long, Long>>()
        val bytes = extract(listOf(one, zero, two), first + last) { n, total -> reads.add(n to total) }
        assertArrayEquals(expected, bytes)
        assertEquals(2L * block to 2L * block, reads.last())
        assertTrue(reads.all { it.second == 2L * block })
        assertTrue(reads.zipWithNext().all { it.first.first <= it.second.first })
    }

    @Test
    fun failedInputCloseDoesNotPublishVerifiedBytes() {
        val failure = assertThrows(IOException::class.java) {
            extract(listOf(replace, zero), last + first, failClose = true)
        }
        assertEquals("Closing test input", failure.message)
    }

    @Test
    fun cancellationKeepsPreviousImageAndRemovesStaging() {
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            extract(listOf(replace, zero), last + first) { _, _ ->
                throw kotlinx.coroutines.CancellationException()
            }
        }
    }

    @Test
    fun rejectsShortDataWrongHashAndOutOfRangeExtents() {
        val ops = listOf(replace, zero)
        assertThrows(IOException::class.java) { extract(ops, last) }
        assertThrows(IOException::class.java) { extract(ops, first + last) }
        val bad = zero.copy(dst_extents = listOf(Extent(Long.MAX_VALUE, 2)))
        assertThrows(IOException::class.java) { extract(listOf(replace, bad), last + first) }
    }
}
