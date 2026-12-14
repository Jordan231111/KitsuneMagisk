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

    private fun extract(ops: List<InstallOperation>, bytes: ByteArray): ByteArray {
        val info = PartitionInfo(expected.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(expected).toByteString())
        val partition = PartitionUpdate("init_boot", new_partition_info = info, operations = ops)
        val manifest = DeltaArchiveManifest(block_size = block, partitions = listOf(partition)).encode()
        val src = File.createTempFile("payload", ".bin")
        val out = File.createTempFile("image", ".img")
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
                val reader = OtaPayloadExtractor(out, mutableListOf(), mutableListOf())
                reader.extract(DataChannel.File(src.inputStream().channel))
            }
            return out.readBytes()
        } finally {
            src.delete()
            out.delete()
        }
    }

    @Test
    fun writesDiscontiguousExtentsAndZerosBeforeHashing() {
        val fill = replace.copy(data_length = block.toLong(), dst_extents = listOf(Extent(1, 1)))
        assertArrayEquals(expected, extract(listOf(replace, fill, zero), last + first))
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
