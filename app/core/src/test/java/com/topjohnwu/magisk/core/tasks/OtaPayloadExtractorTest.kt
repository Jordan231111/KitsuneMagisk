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
        withHash: Boolean = true,
        transform: (DeltaArchiveManifest) -> DeltaArchiveManifest = { it },
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): ByteArray {
        val info = PartitionInfo(expected.size.toLong(),
            if (withHash) MessageDigest.getInstance("SHA-256").digest(expected).toByteString() else null)
        val partition = PartitionUpdate("init_boot", new_partition_info = info, operations = ops)
        val manifest = transform(DeltaArchiveManifest(block_size = block, partitions = listOf(partition))).encode()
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
    fun rejectsDuplicateChosenPartitionsButPreservesPriority() {
        val ops = listOf(replace, zero)
        for (name in listOf("init_boot", "boot")) {
            assertThrows(IOException::class.java) {
                extract(ops, last + first, transform = {
                    val candidate = it.partitions.single().copy(partition_name = name)
                    it.copy(partitions = listOf(candidate, candidate))
                })
            }
        }
        val result = extract(ops, last + first, transform = {
            val init = it.partitions.single()
            val boot = init.copy(partition_name = "boot", operations = emptyList())
            it.copy(partitions = listOf(boot, init))
        })
        assertArrayEquals(expected, result)
    }

    @Test
    fun hashlessImagesNeedCompleteCoverageEvenWithOverlaps() {
        val fill = replace.copy(data_length = block.toLong(), dst_extents = listOf(Extent(1, 1)))
        val source = last + first
        assertArrayEquals(expected, extract(listOf(replace, fill, zero), source, withHash = false))
        // Counting blocks alone would miss the gap at block 1.
        val repeated = zero.copy(dst_extents = listOf(Extent(0, 1)))
        assertThrows(IOException::class.java) {
            extract(listOf(replace, repeated), source, withHash = false)
        }
        assertThrows(IOException::class.java) { extract(listOf(fill), source, withHash = false) }
        assertThrows(IOException::class.java) { extract(listOf(repeated), source, withHash = false) }
    }

    @Test
    fun rejectsBadLaterOperationsBeforeReadingTheFirstBlob() {
        val source = last + first
        val second = replace.copy(data_length = block.toLong(), dst_extents = listOf(Extent(1, 1)))
        for (invalid in listOf(
            second.copy(data_offset = Long.MAX_VALUE),
            second.copy(data_offset = source.size.toLong()),
            second.copy(data_length = block - 1L),
            second.copy(dst_extents = emptyList()),
            second.copy(dst_extents = listOf(Extent(1, Long.MAX_VALUE))),
            second.copy(type = InstallOperation.Type.SOURCE_COPY),
            zero.copy(data_length = 1L)
        )) {
            var reads = 0
            assertThrows(IOException::class.java) {
                extract(listOf(replace, invalid), source) { _, _ -> reads++ }
            }
            assertEquals(0, reads)
        }
    }

    @Test
    fun declaredSignatureBytesCannotSupplyAnOperation() {
        val source = last + first
        val ops = listOf(replace, zero)
        assertThrows(IOException::class.java) {
            extract(ops, source, transform = {
                it.copy(signatures_offset = source.size - 1L, signatures_size = 1L)
            })
        }
        assertArrayEquals(expected, extract(ops, source + byteArrayOf(0), transform = {
            it.copy(signatures_offset = source.size.toLong(), signatures_size = 1L)
        }))
    }

    @Test
    fun optionalOperationHashCoversStoredBytesBeforeDecompression() {
        // Independent Python bz2 and lzma fixtures for the same two source blocks.
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val bz = bytes("425a6839314159265359920aa31100002ce000800408000008200020a93d4198" +
            "aadb719ad0506e0e0f177245385090920aa311")
        val xz = bytes("fd377a585a000004e6d6b4460200210116000000742fe5a3e01fff00285d0009" +
            "effbbffea3b15ee5f83fb2aa2655f868704170150e2d83c1f20eeaa47b4a7deb71816a90" +
            "9a2ca000000de4a22dc8be73000144804000000008746e7db1c467fb020000000004595a")
        for ((type, source) in listOf(
            InstallOperation.Type.REPLACE to (last + first),
            InstallOperation.Type.REPLACE_BZ to bz,
            InstallOperation.Type.REPLACE_XZ to xz
        )) {
            val op = replace.copy(type = type, data_length = source.size.toLong(),
                data_sha256_hash = MessageDigest.getInstance("SHA-256").digest(source).toByteString())
            assertArrayEquals(expected, extract(listOf(op, zero), source))
            val bad = op.copy(data_sha256_hash = ByteArray(32).toByteString())
            assertThrows(IOException::class.java) { extract(listOf(bad, zero), source) }
        }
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
