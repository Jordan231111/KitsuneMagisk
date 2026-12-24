package com.topjohnwu.magisk.core.tasks

import chromeos_update_engine.DeltaArchiveManifest
import chromeos_update_engine.Extent
import chromeos_update_engine.InstallOperation
import chromeos_update_engine.PartitionUpdate
import com.topjohnwu.magisk.core.utils.DataChannel
import com.topjohnwu.magisk.core.utils.ProgressInputStream
import com.topjohnwu.magisk.core.utils.publishReplacing
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest

class OtaPayloadExtractor(
    private val outFile: File,
    private val console: MutableList<String>,
    private val logs: MutableList<String>,
    private val onRead: (bytes: Long, total: Long) -> Unit = { _, _ -> },
) {
    @Throws(IOException::class)
    suspend fun extract(channel: DataChannel) {
        var pending: File? = null
        try {
            val staged = channel.use {
                currentCoroutineContext().ensureActive()
                val manifest = readPayloadHeader(it)
                val dataBase = channel.position()
                val partition = findPartition(manifest)
                console.add("- Found partition ${partition.partition_name}")
                val file = File.createTempFile("ota-", ".part", outFile.absoluteFile.parentFile)
                pending = file
                val actual = extractPartition(it, manifest, dataBase, partition, file)
                val expected = partition.new_partition_info?.hash?.toByteArray()
                if (expected == null) {
                    logs.add("Hash verification skipped")
                } else {
                    if (!expected.contentEquals(actual)) {
                        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
                        throw IOException("Hash mismatch, expected ${expected.hex()}, but got ${actual.hex()}")
                    }
                    logs.add("Hash verification passed")
                }
                file
            }
            // Finish all reads, closes and integrity checks before publishing.
            currentCoroutineContext().ensureActive()
            staged.publishReplacing(outFile)
            pending = null
        } finally {
            if (pending?.delete() == false) logs.add("Could not remove incomplete OTA image")
        }
    }

    @Throws(IOException::class)
    private fun readPayloadHeader(channel: DataChannel): DeltaArchiveManifest {
        val header = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        if (channel.read(header) != header.capacity()) throw EOFException("Truncated OTA header")
        header.flip()
        if (header.int != 0x43724155 || header.long != 2L) throw IOException("Unsupported OTA payload")
        val length = header.long
        val signature = header.int
        // Bound allocations before converting the unsigned on-disk lengths to Int.
        if (length !in 1L..64L * 1024 * 1024 || signature <= 0 ||
            length + signature > channel.size() - header.capacity()
        ) throw IOException("Invalid OTA manifest length")
        val data = ByteBuffer.allocate(length.toInt())
        if (channel.read(data) != data.capacity()) throw EOFException("Truncated OTA manifest")
        channel.position(channel.position() + signature)
        return DeltaArchiveManifest.ADAPTER.decode(data.array())
    }

    @Throws(IOException::class)
    private fun findPartition(manifest: DeltaArchiveManifest): PartitionUpdate {
        for (name in listOf("init_boot", "boot")) {
            val matches = manifest.partitions.asSequence().filter { it.partition_name == name }.take(2).toList()
            if (matches.size > 1) throw IOException("Multiple $name partitions in payload")
            matches.singleOrNull()?.let { return it }
        }
        throw IOException("boot partition not found in payload")
    }

    // Validate the whole plan before resizing the staging file or opening any operation.
    private suspend fun validateOperations(
        partition: PartitionUpdate, size: Long, block: Long, dataSize: Long
    ): Long {
        val hash = partition.new_partition_info?.hash
        if (hash != null && hash.size != 32) throw IOException("Invalid partition hash")
        val coverage = if (hash == null) mutableListOf<Extent>() else null
        val context = currentCoroutineContext()
        var total = 0L
        for (op in partition.operations) {
            context.ensureActive()
            if (op.dst_extents.isEmpty()) throw IOException("Missing destination extent")
            var outputLength = 0L
            for (extent in op.dst_extents) {
                context.ensureActive()
                val start = extent.start_block ?: -1L
                val blocks = extent.num_blocks ?: 0L
                if (start < 0 || blocks <= 0 || blocks > size / block - start ||
                    blocks > (Long.MAX_VALUE - outputLength) / block
                ) throw IOException("Invalid destination extent")
                outputLength += blocks * block
                coverage?.add(extent)
            }
            val length = op.data_length ?: 0L
            val hashSize = op.data_sha256_hash?.size ?: 0
            when (op.type) {
                InstallOperation.Type.ZERO -> {
                    if (length != 0L || hashSize != 0) throw IOException("Unexpected ZERO data")
                    continue
                }
                InstallOperation.Type.REPLACE -> if (length != outputLength)
                    throw IOException("Incorrect replacement length")
                InstallOperation.Type.REPLACE_BZ, InstallOperation.Type.REPLACE_XZ -> Unit
                else -> throw IOException("Unsupported operation type: ${op.type}")
            }
            val offset = op.data_offset ?: 0L
            if (offset < 0 || length <= 0 || length > dataSize - offset || length > Long.MAX_VALUE - total)
                throw IOException("Invalid OTA operation range")
            if (hashSize != 0 && hashSize != 32) throw IOException("Invalid operation hash")
            total += length
        }
        // A final hash can verify implicit zero padding. Without one, require every
        // block to be accounted for, allowing reordered extents and later ZERO fills.
        if (coverage != null) {
            context.ensureActive()
            coverage.sortBy { it.start_block }
            var end = 0L
            for (extent in coverage) {
                context.ensureActive()
                val start = extent.start_block!!
                if (start > end) throw IOException("Incomplete OTA partition")
                end = maxOf(end, start + extent.num_blocks!!)
            }
            if (end != size / block) throw IOException("Incomplete OTA partition")
        }
        return total
    }

    @Throws(IOException::class)
    private suspend fun extractPartition(
        channel: DataChannel,
        manifest: DeltaArchiveManifest,
        dataBase: Long,
        partition: PartitionUpdate,
        staged: File
    ): ByteArray {
        val size = partition.new_partition_info?.size ?: 0L
        val block = (manifest.block_size ?: 4096).toLong()
        if (block <= 0 || size <= 0 || size % block != 0L || partition.operations.isEmpty())
            throw IOException("Invalid partition geometry")
        var dataSize = channel.size() - dataBase
        val signatureOffset = manifest.signatures_offset
        val signatureSize = manifest.signatures_size
        if (signatureOffset != null && signatureSize != null && signatureSize != 0L) {
            if (signatureOffset < 0 || signatureSize < 0 || signatureSize > dataSize - signatureOffset)
                throw IOException("Invalid OTA signature range")
            dataSize = signatureOffset
        }
        val total = validateOperations(partition, size, block, dataSize)
        if (staged.usableSpace < size) throw IOException("Not enough space for OTA image")
        val buffer = ByteArray(64 * 1024)
        val count = partition.operations.size
        var consumed = 0L
        RandomAccessFile(staged, "rw").use { output ->
            output.setLength(size)
            partition.operations.forEachIndexed { index, operation ->
                currentCoroutineContext().ensureActive()
                console.add("\r- Extracting ${index + 1}/$count")
                val zero = operation.type == InstallOperation.Type.ZERO
                if (zero) buffer.fill(0)
                val previous = consumed
                val expected = operation.data_sha256_hash?.takeIf { it.size != 0 }
                val digest = expected?.let { MessageDigest.getInstance("SHA-256") }
                val stream = operationInput(channel, operation, dataBase, digest) { bytes ->
                    consumed = previous + bytes
                    onRead(consumed, total)
                }
                stream.use { input ->
                    for (extent in operation.dst_extents) {
                        output.seek(extent.start_block!! * block)
                        var remaining = extent.num_blocks!! * block
                        while (remaining > 0) {
                            currentCoroutineContext().ensureActive()
                            val len = minOf(buffer.size.toLong(), remaining).toInt()
                            val n = input?.read(buffer, 0, len) ?: len
                            if (n <= 0) throw EOFException("Truncated OTA operation")
                            output.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                    if (input != null && input.read() != -1) throw IOException("Oversized OTA operation")
                }
                // A decoder may finish at a stream boundary before its declared blob ends.
                if (!zero && consumed - previous != operation.data_length)
                    throw IOException("Incomplete OTA operation data")
                if (expected != null && !expected.toByteArray().contentEquals(digest!!.digest()))
                    throw IOException("OTA operation hash mismatch")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            output.seek(0)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = output.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return digest.digest()
        }
    }

    private fun operationInput(
        channel: DataChannel, op: InstallOperation, dataBase: Long,
        digest: MessageDigest?, progress: (Long) -> Unit
    ): InputStream? {
        if (op.type == InstallOperation.Type.ZERO) return null
        val offset = op.data_offset ?: 0L
        val raw = ProgressInputStream(channel.stream(dataBase + offset, op.data_length!!), progress)
        // Operation hashes describe the stored blob, before decompression.
        val input = if (digest == null) raw else DigestInputStream(raw, digest)
        try {
            return when (op.type) {
                InstallOperation.Type.REPLACE -> input
                InstallOperation.Type.REPLACE_BZ -> BZip2CompressorInputStream(input)
                InstallOperation.Type.REPLACE_XZ -> XZCompressorInputStream(input)
                else -> throw IOException("Unsupported operation type: ${op.type}")
            }
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }
}
